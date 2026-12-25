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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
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

    /** Play clip [id], or stop it when it is the one playing. */
    fun togglePlay(id: String) = onMain {
        if (_playing.value == id) return@onMain stopPlaying()
        stopPlaying()
        val clip = _clips.value.firstOrNull { it.id == id } ?: return@onMain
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
    }

    fun init(context: Context) {
        app = context.applicationContext
        // Clips of an earlier process: their answer can no longer come.
        dir().listFiles()?.forEach { it.delete() }
    }

    /**
     * The setting: on with a project, the client certificate (KeyChain alias)
     * of the endpoint shown. Off deletes every clip waiting.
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

    /** A wake was heard and [pcm] is what the listener heard before it (16 kHz mono). */
    fun add(pcm: ShortArray) = onMain {
        if (!enabled || pcm.isEmpty() || !::app.isInitialized) return@onMain
        val now = SystemClock.elapsedRealtime()
        val id = "wake-${System.currentTimeMillis()}"
        val file = File(dir(), "$id.wav")
        try {
            file.writeBytes(WakeTeachLogic.wav(pcm))
        } catch (e: Exception) {
            Log.w(TAG, "could not keep the wake's audio", e)
            return@onMain
        }
        set(_clips.value + Clip(id, now, System.currentTimeMillis(), file))
    }

    /** The user's answer: right or wrong uploads the clip, null (Discard) deletes it. */
    fun answer(id: String, verdict: WakeTeachLogic.Verdict?) = onMain {
        val clip = _clips.value.firstOrNull { it.id == id } ?: return@onMain
        if (verdict == null) {
            drop(clip)
            return@onMain
        }
        if (clip.sending) return@onMain
        val t = target ?: return@onMain drop(clip)
        val alias = certificateAlias
        update(id) { it.copy(sending = true, error = null) }
        scope.launch {
            val error = withContext(Dispatchers.IO) { upload(t, alias, clip.file, verdict) }
            val now = _clips.value.firstOrNull { it.id == id } ?: return@launch
            if (error == null) drop(now) else update(id) { it.copy(sending = false, error = error) }
        }
    }

    /** Null when the generator took the clip; otherwise why not. Blocks: IO only. */
    private fun upload(t: WakeTeachLogic.Target, alias: String?, file: File, verdict: WakeTeachLogic.Verdict): String? = try {
        val pcm = WakeTeachLogic.pcmOf(file.readBytes()) ?: return "The clip could not be read"
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", file.name, WakeTeachLogic.wav(WakeTeachLogic.samplesFor(verdict, pcm)).toRequestBody(WAV))
            .addFormDataPart("kind", verdict.kind)
            .addFormDataPart("setting", WakeTeachLogic.SETTING)
            .build()
        // The certificate goes to the project's host only: this client is for this one
        // request, and it follows no redirects (AraHttp.build).
        val client = AraHttp.build(app, alias, TimeUnit.SECONDS.toMillis(60))
        client.newCall(Request.Builder().url(t.uploadUrl).post(body).build()).execute().use { r ->
            if (r.isSuccessful) null else "The generator answered ${r.code}"
        }
    } catch (e: Exception) {
        Log.w(TAG, "upload failed", e)
        e.message ?: e.javaClass.simpleName
    }

    private fun update(id: String, change: (Clip) -> Clip) = set(_clips.value.map { if (it.id == id) change(it) else it })

    private fun drop(clip: Clip) {
        if (_playing.value == clip.id) stopPlaying()
        clip.file.delete()
        set(_clips.value.filter { it.id != clip.id })
    }

    private fun clear() {
        stopPlaying()
        _clips.value.forEach { it.file.delete() }
        set(emptyList())
    }

    private fun prune() {
        val now = SystemClock.elapsedRealtime()
        // An upload under way finishes first: its answer was given in time.
        val keep = WakeTeachLogic.pending(_clips.value, now) { it.heardAt }.toSet() + _clips.value.filter { it.sending }
        _clips.value.filter { it !in keep }.forEach {
            if (_playing.value == it.id) stopPlaying()
            it.file.delete()
        }
        set(_clips.value.filter { it in keep }, pruned = true)
    }

    private fun set(clips: List<Clip>, pruned: Boolean = false) {
        _clips.value = clips
        main.removeCallbacks(expire)
        if (!pruned && clips.size > WakeTeachLogic.MAX_PENDING) return prune()
        val next = clips.filter { !it.sending }.minOfOrNull { it.heardAt + WakeTeachLogic.KEEP_MS } ?: return
        main.postDelayed(expire, (next - SystemClock.elapsedRealtime()).coerceAtLeast(0))
    }

    private fun dir(): File = File(app.cacheDir, DIR).apply { mkdirs() }

    private val WAV = "audio/wav".toMediaType()

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }
}
