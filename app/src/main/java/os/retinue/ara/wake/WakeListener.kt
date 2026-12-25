package os.retinue.ara.wake

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * One phrase listened for: the instance it wakes, its model file, threshold
 * and the frames in a row that must reach it.
 * Phrases are in [WakeTargets] order, which decides between instances that
 * share a model (see [WakePhraseScorers]).
 */
data class WakePhrase(val endpointId: String, val file: File, val threshold: Float, val frames: Int = 1)

/**
 * One listening session: opens the microphone (16 kHz mono PCM16), runs
 * openWakeWord's pipeline on a dedicated thread, and reports a detection with
 * the instance whose phrase was heard. Several phrases share one pipeline: the
 * audio, the mel and the embedding models run once, and each distinct phrase
 * model scores the same embeddings (each instance with its own threshold). The
 * mic is held only between [start] and [stop]; [WakeRuntime] decides when.
 * [stop] only signals: the thread lets go of the mic within one read (80 ms).
 * A listener started right after another waits for [previous] to let go first,
 * on its own thread, so the main thread never blocks on the audio thread.
 */
class WakeListener(
    context: Context,
    private val phrases: List<WakePhrase>,
    private var previous: WakeListener? = null,
    private val onDetected: (endpointId: String) -> Unit,
    private val onError: (String) -> Unit,
    /**
     * The listener's recording is about to start ([onRecording]) and was
     * released ([onReleased]), with its audio session id; from the audio thread.
     */
    private val onRecording: (Int) -> Unit = {},
    private val onReleased: (Int) -> Unit = {},
) {
    private val melFile: File = WakeModelFiles.melFile(context)
    private val embeddingFile: File = WakeModelFiles.embeddingFile(context)

    init {
        require(phrases.isNotEmpty()) { "A listener needs a phrase" }
    }

    @Volatile private var running = false
    @Volatile private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread(::loop, "wake-listener").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    /** Stop and release the mic. Returns at once; the thread lets go of the mic shortly. */
    fun stop() {
        running = false
        thread?.interrupt()
    }

    /** Wait (off the main thread) until this listener's thread has released the mic. */
    private fun awaitReleased(timeoutMs: Long) {
        val t = thread ?: return
        if (t === Thread.currentThread()) return
        try {
            t.join(timeoutMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // The caller (WakeRuntime) only starts a listener with RECORD_AUDIO granted.
    @SuppressLint("MissingPermission")
    private fun loop() {
        var models: OnnxWakeModels? = null
        var record: AudioRecord? = null
        try {
            previous?.awaitReleased(1_000)
            previous = null
            // Clear an interrupt from stop(); `running` says whether to go on.
            Thread.interrupted()
            if (!running) return
            // Each distinct model file is loaded once, however many instances listen for it.
            val files = phrases.map { it.file }.distinct()
            models = OnnxWakeModels(melFile, embeddingFile, files)
            val m = models
            val features = WakeFeatures(m::melspectrogram, m::embedding, m.maxKeywordFrames)
            val scorers = WakePhraseScorers(
                phrases.map { it.threshold },
                phrases.map { files.indexOf(it.file) },
                phrases.map { it.frames },
            )
            val scores = FloatArray(files.size)

            val minBuffer = AudioRecord.getMinBufferSize(
                WakeFeatures.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferBytes = maxOf(minBuffer, WakeFeatures.CHUNK * 2 * 4)
            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                WakeFeatures.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("The microphone could not be opened")
            }
            // Announced before it starts, so its own recording never counts as another app's.
            onRecording(record.audioSessionId)
            record.startRecording()
            val buf = ShortArray(WakeFeatures.CHUNK)
            // "Teach wake word" (WakeClips): the last few seconds heard, in memory only, for the clip of a wake.
            val ring = if (WakeClips.enabled) ShortArray(WakeTeachLogic.RING_SAMPLES) else null
            var ringPos = 0
            var ringFilled = 0
            while (running) {
                val n = record.read(buf, 0, buf.size)
                if (n < 0) throw IllegalStateException("Microphone read failed ($n)")
                if (n == 0) continue
                if (ring != null) {
                    for (k in 0 until n) {
                        ring[ringPos] = buf[k]
                        ringPos = (ringPos + 1) % ring.size
                    }
                    ringFilled = minOf(ring.size, ringFilled + n)
                }
                var heard: String? = null
                features.push(buf, n) { window ->
                    if (heard != null) return@push
                    for (i in files.indices) scores[i] = m.score(i, window)
                    heard = scorers.onScores(scores, SystemClock.elapsedRealtime())?.let { phrases[it].endpointId }
                }
                val woken = heard
                if (woken != null && running) {
                    running = false
                    if (ring != null) WakeClips.add(WakeTeachLogic.snapshot(ring, ringPos, ringFilled))
                    onDetected(woken)
                }
            }
        } catch (e: Exception) {
            if (running) {
                Log.w(TAG, "wake listening failed", e)
                running = false
                onError(e.message ?: e.javaClass.simpleName)
            }
        } finally {
            record?.let {
                val sessionId = it.audioSessionId
                runCatching { it.stop() }
                runCatching { it.release() }
                onReleased(sessionId)
            }
            models?.close()
        }
    }

    private companion object {
        const val TAG = "WakeListener"
    }
}
