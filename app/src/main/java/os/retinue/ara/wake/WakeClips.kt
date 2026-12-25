package os.retinue.ara.wake

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import os.retinue.ara.net.AraHttp
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The clips of "Teach wake word" (see [WakeTeachLogic]): each wake's audio,
 * kept in the app's cache for [WakeTeachLogic.KEEP_MS] while the user decides.
 * It can be played first; Right or Wrong uploads it to the generator project with the client
 * certificate of the endpoint shown, and deletes it once the generator has it;
 * Discard deletes it at once; unanswered, it is deleted when its time is up.
 * Nothing is uploaded without a tap. Main thread, except the upload.
 */
object WakeClips {

    private const val TAG = "WakeClips"
    private const val DIR = "wake-clips"

    /** One wake's audio waiting for the user's answer. */
    data class Clip(
        val id: String,
        /** [SystemClock.elapsedRealtime] of the wake. */
        val heardAt: Long,
        /** Wall-clock time of the wake, for the strip. */
        val heardAtWall: Long,
        val file: File,
        /** An upload of it is under way. */
        val sending: Boolean = false,
        /** Why the last upload failed (the clip stays for another try), or null. */
        val error: String? = null,
        /** [SystemClock.elapsedRealtime] after which it is deleted unanswered. */
        val expiresAt: Long = heardAt + WakeTeachLogic.KEEP_MS,
    )

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The setting is on and names a project: the listener keeps its audio, and wakes leave clips. */
    @Volatile var enabled: Boolean = false
        private set
    private var target: WakeTeachLogic.Target? = null
    private var certificateAlias: String? = null

    private val _clips = MutableStateFlow<List<Clip>>(emptyList())

    /** The clips waiting, oldest first (the strip asks about the first). */
    val clips: StateFlow<List<Clip>> = _clips.asStateFlow()

    private val expire = Runnable { prune() }

    private var player: MediaPlayer? = null
    private val _playing = MutableStateFlow<String?>(null)

    /** The clip being played (its id), or null. */
    val playing: StateFlow<String?> = _playing.asStateFlow()

    /** The upload under way, by clip id: Discard and switching off cancel it. */
    private val calls = mutableMapOf<String, Call>()

    /** Play clip [id], or stop it when it is the one playing. Wake detection pauses meanwhile. */
    fun togglePlay(id: String) = onMain {
        prune()
        if (_playing.value == id) return@onMain stopPlaying()
        stopPlaying()
        val clip = _clips.value.firstOrNull { it.id == id } ?: return@onMain
        // Before the sound starts: the listener lets go of the mic first.
        WakeRuntime.setClipPlaying(true)
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(clip.file.path)
                setOnCompletionListener { stopPlaying() }
                setOnErrorListener { _, _, _ -> stopPlaying(); true }
                prepare()
                start()
            }
            _playing.value = id
        } catch (e: Exception) {
            Log.w(TAG, "could not play the clip", e)
            stopPlaying()
        }
    }

    private fun stopPlaying() {
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
        _playing.value = null
        WakeRuntime.setClipPlaying(false)
    }

    fun init(context: Context) {
        app = context.applicationContext
        // Clips of an earlier process: their answer can no longer come.
        dir().listFiles()?.forEach { it.delete() }
    }

    /**
     * The setting: on with a project, the client certificate (KeyChain alias)
     * of the endpoint shown. Off deletes every clip waiting and cancels uploads.
     */
    fun configure(on: Boolean, url: String?, alias: String?) = onMain {
        target = if (on) WakeTeachLogic.parseTarget(url) else null
        certificateAlias = alias
        val was = enabled
        enabled = target != null
        if (!enabled) clear()
        // The listener sets up its audio ring when it starts: start it afresh.
        if (was != enabled) WakeRuntime.refresh()
    }

    /** A wake was heard and [pcm] is what the listener heard before it (16 kHz mono). Any thread. */
    fun add(pcm: ShortArray) {
        if (!enabled || pcm.isEmpty() || !::app.isInitialized) return
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val id = "wake-$wall"
        val file = File(dir(), "$id.wav")
        scope.launch {
            val written = withContext(Dispatchers.IO) {
                runCatching { file.writeBytes(WakeTeachLogic.wav(pcm)) }
                    .onFailure { Log.w(TAG, "could not keep the wake's audio", it) }
                    .isSuccess
            }
            // Switched off while writing: the clip goes at once.
            if (!written || !enabled) return@launch run { file.delete() }
            set(_clips.value + Clip(id, now, wall, file, expiresAt = now + WakeTeachLogic.KEEP_MS))
        }
    }

    /** Drop what has expired: when the app comes to the front (a timer does not run in deep sleep). */
    fun check() = onMain { prune() }

    /**
     * The user's answer: right or wrong uploads the clip, null (Discard) deletes
     * it. The strip offers no Discard while a clip is sent; switching the
     * setting off still cancels an upload under way (which the generator may
     * have received in full already).
     */
    fun answer(id: String, verdict: WakeTeachLogic.Verdict?) = onMain {
        prune()
        val clip = _clips.value.firstOrNull { it.id == id } ?: return@onMain
        if (verdict == null) {
            drop(clip)
            return@onMain
        }
        if (clip.sending) return@onMain
        val t = target ?: return@onMain drop(clip)
        val alias = certificateAlias
        verdicts[id] = verdict
        update(id) { it.copy(sending = true, error = null) }
        scope.launch {
            val error = withContext(Dispatchers.IO) { upload(id, t, alias, clip.file) }
            synchronized(calls) { calls.remove(id) }
            // Discarded or switched off meanwhile: nothing more to do.
            val now = _clips.value.firstOrNull { it.id == id } ?: return@launch
            if (error == null) {
                drop(now)
            } else {
                // Another try gets a little time, also when the clip would have expired meanwhile.
                val grace = SystemClock.elapsedRealtime() + WakeTeachLogic.RETRY_GRACE_MS
                update(id) { it.copy(sending = false, error = error, expiresAt = maxOf(it.expiresAt, grace)) }
            }
        }
    }

    /** Null when the generator took the clip; otherwise why not. Blocks: IO only. */
    private fun upload(id: String, t: WakeTeachLogic.Target, alias: String?, file: File): String? = try {
        val pcm = WakeTeachLogic.pcmOf(file.readBytes()) ?: return "The clip could not be read"
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", file.name, WakeTeachLogic.wav(WakeTeachLogic.uploadSamples(pcm)).toRequestBody(WAV))
            .addFormDataPart("kind", verdict(id)?.kind ?: return "Discarded")
            .addFormDataPart("setting", WakeTeachLogic.SETTING)
            .build()
        // The certificate goes to the project's host only: a client of its own for the
        // generator, with no redirects (AraHttp.build).
        val call = client(alias).newCall(Request.Builder().url(t.uploadUrl).post(body).build())
        synchronized(calls) { calls[id] = call }
        // Discarded between the tap and here: cancel() reaches the call now.
        if (verdict(id) == null) call.cancel()
        call.execute().use { r ->
            if (r.isSuccessful) null else "The generator answered ${r.code}"
        }
    } catch (e: Exception) {
        Log.w(TAG, "upload failed", e)
        // A renewed certificate under the same alias: the next try builds a fresh client.
        if (e is javax.net.ssl.SSLException) synchronized(this) { http = null }
        if (alias == null) {
            "${e.message ?: e.javaClass.simpleName} (the endpoint shown has no client certificate)"
        } else {
            e.message ?: e.javaClass.simpleName
        }
    }

    private fun verdict(id: String): WakeTeachLogic.Verdict? = verdicts[id]

    /** The verdict of each clip being sent (read on the IO thread, so the main thread's list is not). */
    private val verdicts = java.util.concurrent.ConcurrentHashMap<String, WakeTeachLogic.Verdict>()

    private var http: Pair<String?, OkHttpClient>? = null

    /** One client per certificate, kept: building one per tap would leave a pool behind each time. */
    @Synchronized
    private fun client(alias: String?): OkHttpClient {
        http?.let { (a, c) -> if (a == alias) return c }
        val c = AraHttp.build(app, alias, TimeUnit.SECONDS.toMillis(60))
        http = alias to c
        return c
    }

    private fun update(id: String, change: (Clip) -> Clip) = set(_clips.value.map { if (it.id == id) change(it) else it })

    private fun drop(clip: Clip) {
        if (_playing.value == clip.id) stopPlaying()
        verdicts.remove(clip.id)
        synchronized(calls) { calls.remove(clip.id) }?.cancel()
        clip.file.delete()
        set(_clips.value.filter { it.id != clip.id })
    }

    private fun clear() {
        _clips.value.forEach { drop(it) }
    }

    private fun prune() {
        val now = SystemClock.elapsedRealtime()
        // An upload under way finishes first: its answer was given in time.
        val keep = WakeTeachLogic.pending(_clips.value, now) { it.expiresAt }.toSet() + _clips.value.filter { it.sending }
        _clips.value.filter { it !in keep }.forEach { drop(it) }
        set(_clips.value, pruned = true)
    }

    private fun set(clips: List<Clip>, pruned: Boolean = false) {
        _clips.value = clips
        main.removeCallbacks(expire)
        if (!pruned && clips.size > WakeTeachLogic.MAX_PENDING) return prune()
        val next = clips.filter { !it.sending }.minOfOrNull { it.expiresAt } ?: return
        main.postDelayed(expire, (next - SystemClock.elapsedRealtime()).coerceAtLeast(0))
    }

    private fun dir(): File = File(app.cacheDir, DIR).apply { mkdirs() }

    private val WAV = "audio/wav".toMediaType()

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }
}
