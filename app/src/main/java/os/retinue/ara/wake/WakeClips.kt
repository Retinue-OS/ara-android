package os.retinue.ara.wake

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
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
 * kept on the phone, in the app's own storage, for the time the user chose
 * (a day unless set otherwise), so a night's wakes can be gone through in the
 * morning. Each can be played; Right or Wrong uploads it to the generator
 * project with the client certificate of the endpoint shown and deletes it
 * once the generator has it; Discard deletes it; unanswered, it is deleted
 * when its time is up. A clip after which the page's voice conversation heard
 * no speech is marked silent, a likely false wake; one no conversation
 * followed at all is marked unanswered, a weaker hint. Nothing is uploaded
 * without a tap. The clips and their list survive a restart of the app or the
 * phone; times are wall-clock. Main thread, except file work and uploads.
 */
object WakeClips {

    private const val TAG = "WakeClips"
    private const val DIR = "wake-clips"
    private const val INDEX = "index.json"

    /** One wake's audio waiting for the user's answer. */
    @Serializable
    data class Clip(
        val id: String,
        /** Wall-clock time of the wake (ms). */
        val heardAt: Long,
        /**
         * After a failed upload: kept at least until then (wall-clock ms) for
         * another try, whatever the keep time says; 0 otherwise. Expiry itself
         * is [heardAt] plus the keep time chosen now (see [expiresAt]), so a
         * shorter choice applies to the clips waiting too.
         */
        val retryUntil: Long = 0L,
        /**
         * True: the voice conversation the wake opened closed without speech,
         * a likely false wake; false: speech followed; null: unknown.
         */
        val silent: Boolean? = null,
        /**
         * No voice conversation began within a few minutes of the wake: the
         * wake never reached the page (the phone stayed locked, nobody reached
         * for it). A hint of its own, weaker than [silent]: also a wake nobody
         * could answer (notifications off, the phone out of reach) looks so,
         * so "Mark all silent ones Wrong" leaves these out.
         */
        val unanswered: Boolean = false,
        /** An upload of it is under way (not stored: an upload does not outlive the process). */
        @Transient val sending: Boolean = false,
        /** Why the last upload failed (the clip stays for another try), or null. */
        @Transient val error: String? = null,
    )

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val json = Json { ignoreUnknownKeys = true }

    /** The setting is on and names a project: the listener keeps its audio, and wakes leave clips. */
    @Volatile var enabled: Boolean = false
        private set
    private var target: WakeTeachLogic.Target? = null
    private var certificateAlias: String? = null
    private var keepMs: Long = WakeTeachLogic.keepMs(WakeTeachLogic.DEFAULT_KEEP_HOURS)
    private var noSpeechMs: Long = 8_000L

    private val _clips = MutableStateFlow<List<Clip>>(emptyList())

    /** The clips waiting, oldest first. */
    val clips: StateFlow<List<Clip>> = _clips.asStateFlow()

    private val expire = Runnable { prune() }

    /**
     * No voice conversation within [WakeTeachLogic.UNANSWERED_MS] of the last
     * wake: it is marked unanswered. The wake stays the one a later voice flag
     * speaks for, which then replaces the mark.
     */
    private val unanswered = Runnable {
        val (id, _) = lastWake ?: return@Runnable
        if (voiceOnAt != null) return@Runnable
        mark(id) { it.copy(unanswered = true) }
    }

    private var player: MediaPlayer? = null
    private val _playing = MutableStateFlow<String?>(null)

    /** The clip being played (its id), or null. */
    val playing: StateFlow<String?> = _playing.asStateFlow()

    /** The upload under way, by clip id: switching off cancels it. */
    private val calls = mutableMapOf<String, Call>()

    /** The verdict of each clip being sent (read on the IO thread). */
    private val verdicts = java.util.concurrent.ConcurrentHashMap<String, WakeTeachLogic.Verdict>()

    /** The last wake's clip (id and time) until the page's voice flag tells what followed it. */
    private var lastWake: Pair<String, Long>? = null
    private var voiceOnAt: Long? = null

    fun init(context: Context) {
        app = context.applicationContext
        // Clips of builds that kept them in the cache only: their answer can no longer come.
        File(app.cacheDir, DIR).deleteRecursively()
        // At most 50 small entries: read before anything can add, prune or save, so no
        // early write can replace the stored list, nor its files be taken for strays.
        val stored = load()
        loaded = true
        _clips.value = stored
        // Pruned once the settings say how long clips wait (configure), not with a default before.
    }

    /** [configure] has run: the keep time is the user's, so expiry may delete. */
    private var configured = false

    /** The stored list has been read ([init]): only then is it saved, and are files cleaned up. */
    @Volatile private var loaded = false

    /** When clip [c] is deleted unanswered (wall-clock ms). */
    private fun expiresAt(c: Clip): Long = maxOf(c.heardAt + keepMs, c.retryUntil)

    /**
     * The setting: on with a project, the client certificate (KeyChain alias)
     * of the endpoint shown, how long clips wait, and the page's no-speech
     * window. Switched off, every clip waiting is deleted and uploads are
     * cancelled; with an address that names no project, no new clips are kept
     * and none sent, but those waiting stay.
     */
    fun configure(on: Boolean, url: String?, alias: String?, keepHours: Int, noSpeech: Long) = onMain {
        target = if (on) WakeTeachLogic.parseTarget(url) else null
        certificateAlias = alias
        keepMs = WakeTeachLogic.keepMs(keepHours)
        noSpeechMs = noSpeech
        val was = enabled
        configured = true
        enabled = target != null
        // Only switching off deletes the clips: a mistyped address keeps them (and sends none).
        if (!on) clear() else if (::app.isInitialized) prune()
        // The listener sets up its audio ring when it starts: start it afresh.
        if (was != enabled) WakeRuntime.refresh()
    }

    /** A wake was heard and [pcm] is what the listener heard before it (16 kHz mono). Any thread. */
    fun add(pcm: ShortArray) {
        if (!enabled || pcm.isEmpty() || !::app.isInitialized) return
        val now = System.currentTimeMillis()
        val id = "wake-$now"
        val file = file(id)
        scope.launch {
            // On the main thread before the write: the page's voice flag may come while it runs.
            lastWake = id to now
            voiceOnAt = null
            main.removeCallbacks(unanswered)
            main.postDelayed(unanswered, WakeTeachLogic.UNANSWERED_MS)
            val written = withContext(Dispatchers.IO) {
                runCatching { file.writeBytes(WakeTeachLogic.wav(pcm)) }
                    .onFailure { Log.w(TAG, "could not keep the wake's audio", it) }
                    .isSuccess
            }
            // Switched off while writing: the clip goes at once.
            if (!written || !enabled) return@launch run { file.delete() }
            // The voice flag may have come and gone during the write: its verdict is applied now.
            val marks = pendingMarks?.takeIf { it.first == id }?.second
            pendingMarks = null
            val clip = Clip(id, now)
            set(_clips.value + (marks?.invoke(clip) ?: clip))
            prune()
        }
    }

    /**
     * The page's voice flag (RetinueShell.setVoiceActive) changed: on and off
     * again soon after a wake tells whether speech followed it. Main thread.
     */
    fun voiceActive(active: Boolean) = onMain {
        val (id, wakeAt) = lastWake ?: return@onMain
        val now = System.currentTimeMillis()
        if (active) {
            // A conversation began: whatever it turns out to be, the wake was answered.
            if (voiceOnAt == null) voiceOnAt = now
            main.removeCallbacks(unanswered)
            mark(id) { it.copy(unanswered = false) }
            return@onMain
        }
        val on = voiceOnAt ?: return@onMain
        lastWake = null
        voiceOnAt = null
        val silent = WakeTeachLogic.silentAfter(wakeAt, on, now, noSpeechMs) ?: return@onMain
        mark(id) { it.copy(silent = silent) }
    }

    /** Change clip [id], or, while it is still being written, remember the change for it. */
    private fun mark(id: String, change: (Clip) -> Clip) {
        if (_clips.value.any { it.id == id }) {
            update(id, change)
        } else {
            val before = pendingMarks?.takeIf { it.first == id }?.second
            pendingMarks = id to { c: Clip -> change(before?.invoke(c) ?: c) }
        }
    }

    /** File work under way (deletes, the list's write), for [pruneAndSettle] to wait for. */
    private val ioJobs = mutableSetOf<kotlinx.coroutines.Job>()

    private fun io(block: () -> Unit) {
        val job = scope.launch(Dispatchers.IO) { block() }
        synchronized(ioJobs) { ioJobs += job }
        job.invokeOnCompletion { synchronized(ioJobs) { ioJobs -= job } }
    }

    /** Marks that came before their clip was written. */
    private var pendingMarks: Pair<String, (Clip) -> Clip>? = null

    /** Drop what has expired: when the app comes to the front (a timer does not run in deep sleep). */
    fun check() = onMain { prune() }

    /**
     * For the expiry alarm (WakeClipsExpiry): once the settings are read,
     * prune, then wait for the file deletes and the list's write; [done] runs
     * after, or after [timeoutMs] at the latest. Main thread.
     */
    fun pruneAndSettle(timeoutMs: Long, done: () -> Unit) = onMain {
        val started = android.os.SystemClock.elapsedRealtime()
        fun attempt() {
            if (!configured && android.os.SystemClock.elapsedRealtime() - started < timeoutMs) {
                main.postDelayed({ attempt() }, 200)
                return
            }
            prune()
            // File deletes and the list's write run on IO: wait for those under way.
            val jobs = synchronized(ioJobs) { ioJobs.toList() }
            scope.launch {
                kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { jobs.forEach { it.join() } }
                done()
            }
        }
        attempt()
    }

    /**
     * The user's answer: right or wrong uploads the clip, null (Discard)
     * deletes it. No answer is taken while it is sent (the generator may have
     * it already).
     */
    fun answer(id: String, verdict: WakeTeachLogic.Verdict?) = onMain {
        prune()
        val clip = _clips.value.firstOrNull { it.id == id } ?: return@onMain
        if (clip.sending) return@onMain
        if (verdict == null) return@onMain drop(clip)
        val t = target ?: return@onMain
        send(clip, t, verdict)
    }

    /** Every silent clip (no speech followed its wake) as Wrong, one after another. */
    fun answerSilentWrong() = onMain {
        prune()
        val t = target ?: return@onMain
        val ids = _clips.value.filter { it.silent == true && !it.sending }.map { it.id }
        if (ids.isEmpty()) return@onMain
        ids.forEach { id -> update(id) { it.copy(sending = true, error = null) } }
        scope.launch {
            try {
                for (id in ids) {
                    val clip = _clips.value.firstOrNull { it.id == id } ?: continue
                    // Switched off or changed meanwhile: the rest wait for another tap.
                    val now = target ?: break
                    if (now != t) break
                    send(clip, now, WakeTeachLogic.Verdict.Wrong).join()
                }
            } finally {
                // Whatever ended the loop, none of these stays marked as being sent.
                val stuck = ids.filter { id -> verdicts[id] == null }
                set(_clips.value.map { if (it.id in stuck && it.sending) it.copy(sending = false) else it })
            }
        }
    }

    private fun send(clip: Clip, t: WakeTeachLogic.Target, verdict: WakeTeachLogic.Verdict): kotlinx.coroutines.Job {
        val id = clip.id
        val alias = certificateAlias
        verdicts[id] = verdict
        update(id) { it.copy(sending = true, error = null) }
        return scope.launch {
            val error = withContext(Dispatchers.IO) { upload(id, t, alias, file(id)) }
            synchronized(calls) { calls.remove(id) }
            verdicts.remove(id)
            // Switched off meanwhile: nothing more to do.
            val now = _clips.value.firstOrNull { it.id == id } ?: return@launch
            if (error == null) {
                drop(now)
            } else {
                // Another try gets a little time, also when the clip would have expired meanwhile.
                val grace = System.currentTimeMillis() + WakeTeachLogic.RETRY_GRACE_MS
                update(id) { it.copy(sending = false, error = error, retryUntil = grace) }
            }
        }
    }

    /** Null when the generator took the clip; otherwise why not. Blocks: IO only. */
    private fun upload(id: String, t: WakeTeachLogic.Target, alias: String?, file: File): String? = try {
        val pcm = WakeTeachLogic.pcmOf(file.readBytes()) ?: return "The clip could not be read"
        val kind = verdicts[id]?.kind ?: return "Cancelled"
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", file.name, WakeTeachLogic.wav(WakeTeachLogic.uploadSamples(pcm)).toRequestBody(WAV))
            .addFormDataPart("kind", kind)
            .addFormDataPart("setting", WakeTeachLogic.SETTING)
            .build()
        // The certificate goes to the project's host only: a client of its own for the
        // generator, with no redirects (AraHttp.build).
        val call = client(alias).newCall(Request.Builder().url(t.uploadUrl).post(body).build())
        synchronized(calls) { calls[id] = call }
        // Switched off between the tap and here: cancel() reaches the call now.
        if (verdicts[id] == null) call.cancel()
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

    private var http: Pair<String?, OkHttpClient>? = null

    /** One client per certificate, kept: building one per tap would leave a pool behind each time. */
    @Synchronized
    private fun client(alias: String?): OkHttpClient {
        http?.let { (a, c) -> if (a == alias) return c }
        val c = AraHttp.build(app, alias, TimeUnit.SECONDS.toMillis(60))
        http = alias to c
        return c
    }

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
                setDataSource(file(clip.id).path)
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

    private fun update(id: String, change: (Clip) -> Clip) = set(_clips.value.map { if (it.id == id) change(it) else it })

    private fun drop(clip: Clip) {
        if (_playing.value == clip.id) stopPlaying()
        verdicts.remove(clip.id)
        synchronized(calls) { calls.remove(clip.id) }?.cancel()
        if (lastWake?.first == clip.id) lastWake = null
        set(_clips.value.filter { it.id != clip.id })
        val f = file(clip.id)
        io { f.delete() }
    }

    private fun clear() {
        _clips.value.forEach { drop(it) }
        if (::app.isInitialized) io { File(app.noBackupFilesDir, DIR).listFiles()?.forEach { it.delete() } }
    }

    private fun prune() {
        if (!::app.isInitialized || !configured) return
        val now = System.currentTimeMillis()
        // An upload under way finishes first: its answer was given in time.
        // A clip from the future (the clock was set back) would never expire: it goes now.
        val current = _clips.value.filter { it.heardAt <= now + 60_000L }
        val keep = WakeTeachLogic.pending(current, now) { expiresAt(it) }.toSet() + _clips.value.filter { it.sending }
        _clips.value.filter { it !in keep }.forEach { drop(it) }
        set(_clips.value, pruned = true)
    }

    private fun set(clips: List<Clip>, pruned: Boolean = false) {
        if (!::app.isInitialized) return
        _clips.value = clips
        save(clips)
        main.removeCallbacks(expire)
        if (!pruned && clips.size > WakeTeachLogic.MAX_PENDING) return prune()
        val next = clips.filter { !it.sending }.minOfOrNull { expiresAt(it) }
        // Also when the process is gone or the phone sleeps: an alarm starts the app, whose init prunes.
        if (next != armedFor) {
            armedFor = next
            WakeClipsExpiry.schedule(app, next)
        }
        next ?: return
        main.postDelayed(expire, (next - System.currentTimeMillis()).coerceIn(0, 3_600_000L))
    }

    /** The list, written on IO; only the latest write is made (each carries the whole list). */
    private val saveSeq = java.util.concurrent.atomic.AtomicInteger()
    private fun save(clips: List<Clip>) {
        if (!::app.isInitialized || !loaded) return
        val seq = saveSeq.incrementAndGet()
        val text = json.encodeToString(ListSerializer(Clip.serializer()), clips)
        io { write(seq, text) }
    }

    private val writeLock = Any()

    /** The expiry the alarm is set for (null: none), so it is set only when that changes. */
    private var armedFor: Long? = -1L

    private fun write(seq: Int, text: String) {
        synchronized(writeLock) {
            if (seq != saveSeq.get()) return
            // Nothing kept and nothing ever was (the feature off): no folder for it.
            if (text == "[]" && !File(app.noBackupFilesDir, DIR).isDirectory) return
            val f = File(dir(), INDEX)
            val tmp = File(dir(), "$INDEX.tmp")
            try {
                tmp.writeText(text)
                if (!tmp.renameTo(f)) throw java.io.IOException("rename failed")
            } catch (e: Exception) {
                Log.w(TAG, "could not save the clip list", e)
            }
        }
    }

    /** The stored list, without entries whose file is gone; files no entry names are deleted. IO. */
    private fun load(): List<Clip> {
        if (!File(app.noBackupFilesDir, DIR).isDirectory) return emptyList()
        val list = runCatching {
            json.decodeFromString(ListSerializer(Clip.serializer()), File(dir(), INDEX).readText())
        }.getOrDefault(emptyList())
        val known = list.filter { file(it.id).exists() }
        val names = known.map { file(it.id).name }.toSet()
        // A clip file no entry names: written by a process that died before saving the list.
        dir().listFiles()?.filter { it.name.endsWith(".wav") && it.name !in names }?.forEach { it.delete() }
        return known
    }

    /** The app's own storage that Android never backs up (not the cache, which it may clear). */
    private fun dir(): File = File(app.noBackupFilesDir, DIR).apply { mkdirs() }

    private fun file(id: String): File = File(dir(), "$id.wav")

    private val WAV = "audio/wav".toMediaType()

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }
}
