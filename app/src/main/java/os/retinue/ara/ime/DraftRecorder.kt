package os.retinue.ara.ime

import android.content.Context
import android.media.MediaRecorder
import android.util.Log
import java.io.File

/**
 * One dictation take for the Ara keyboard: AAC in an MP4 container in the
 * app's cache, which the instance's STT service decodes like the web app's
 * recordings. The file is the caller's to delete once it is sent or dropped.
 */
class DraftRecorder(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var file: File? = null

    val recording: Boolean get() = recorder != null

    /** Start a take; [onMaxDuration] fires (on the main thread) when it reaches [AraKeyboardLogic.MAX_TAKE_MS]. */
    fun start(onMaxDuration: () -> Unit): Boolean {
        if (recorder != null) return true
        val out = File.createTempFile("take-", ".m4a", context.cacheDir)
        val r = MediaRecorder(context)
        return try {
            r.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(16000)
            r.setAudioEncodingBitRate(48000)
            r.setAudioChannels(1)
            r.setMaxDuration(AraKeyboardLogic.MAX_TAKE_MS)
            r.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) onMaxDuration()
            }
            r.setOutputFile(out)
            r.prepare()
            r.start()
            recorder = r
            file = out
            true
        } catch (e: Exception) {
            Log.w(TAG, "recording did not start: ${e.message}")
            r.release()
            out.delete()
            false
        }
    }

    /** End the take and hand over its file; null when nothing usable was recorded. */
    fun stop(): File? {
        val r = recorder ?: return null
        val f = file
        recorder = null
        file = null
        val ok = runCatching { r.stop() }.isSuccess // throws when no audio arrived at all
        r.release()
        if (!ok) {
            f?.delete()
            return null
        }
        return f
    }

    /** End the take and throw it away. */
    fun discard() {
        stop()?.delete()
    }

    companion object {
        const val MIME = "audio/mp4"
        private const val TAG = "AraKeyboard"
    }
}
