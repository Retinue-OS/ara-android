package os.retinue.ara.web

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.util.Locale
import os.retinue.ara.R
import os.retinue.ara.shell.ShellMessages
import os.retinue.ara.shell.ShellVoice
import os.retinue.ara.shell.WebMessage

/**
 * Android TextToSpeech behind the page's `speechSynthesis` stand-in (see
 * assets/retinue-shell.js). The page keeps the queue and hands over one
 * utterance at a time; this side speaks it and reports start / boundary / end /
 * error by utterance id. Stops the page asked for are not reported: it has
 * already decided what a cancel or pause means for the utterance.
 *
 * Stops from outside the page are reported as an `interrupted` error, which
 * the web Reader takes as a pause with its place kept: another app taking the
 * audio (an incoming call, a video, a voice assistant), and the Stop action of
 * the notification shown while it speaks, so the voice can be silenced from
 * the notification shade or the lock screen without going back to the app.
 *
 * [emit] runs a script in the page; it is always called on the main thread.
 */
class NativeSpeech(context: Context, private val emit: (String) -> Unit) {

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private val notifications = NotificationManagerCompat.from(appContext)
    private var notificationShown = false
    private val hideNotification = Runnable { cancelNotification() }

    /** When an outside stop fell between two of the page's utterances (see [interrupt]). */
    private var gapInterruptAt = 0L

    private var ready = false
    private var failed = false
    private var pendingSpeak: WebMessage.Speak? = null
    private var voicesRequested = false

    /** The utterance currently handed to the engine (stale callbacks are ignored). */
    @Volatile private var currentId: Long = -1

    private val tts: TextToSpeech = TextToSpeech(appContext) { status -> main.post { onInit(status) } }

    private fun onInit(status: Int) {
        ready = status == TextToSpeech.SUCCESS
        failed = !ready
        if (ready) {
            tts.setAudioAttributes(attributes)
            tts.setOnUtteranceProgressListener(progress)
        }
        if (voicesRequested) sendVoices()
        pendingSpeak?.let {
            pendingSpeak = null
            speak(it)
        }
    }

    fun handle(message: WebMessage) {
        when (message) {
            is WebMessage.Speak -> speak(message)
            WebMessage.StopSpeaking -> stop()
            WebMessage.Voices -> sendVoices()
            else -> Unit
        }
    }

    private fun speak(m: WebMessage.Speak) {
        if (failed) {
            emit(ShellMessages.speechError(m.id, "synthesis-unavailable"))
            return
        }
        if (!ready) {
            // The engine binds asynchronously; the latest request wins.
            pendingSpeak?.let { emit(ShellMessages.speechError(it.id, "interrupted")) }
            pendingSpeak = m
            return
        }
        if (m.text.length > TextToSpeech.getMaxSpeechInputLength()) {
            emit(ShellMessages.speechError(m.id, "text-too-long"))
            return
        }
        applyVoice(m)
        tts.setSpeechRate(m.rate)
        tts.setPitch(if (m.pitch <= 0f) 1f else m.pitch)
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, m.volume) }
        if (gapInterruptAt != 0L) {
            val recent = SystemClock.uptimeMillis() - gapInterruptAt < HIDE_DELAY_MS
            gapInterruptAt = 0L
            if (recent) {
                // Stopped from outside just before this piece arrived: it is the
                // next piece of what the user stopped, not a new request.
                emit(ShellMessages.speechError(m.id, "interrupted"))
                return
            }
        }
        currentId = m.id
        if (!requestFocus()) {
            // A call is ringing or in progress: do not talk over it.
            currentId = -1
            emit(ShellMessages.speechError(m.id, "interrupted"))
            return
        }
        val result = tts.speak(m.text, TextToSpeech.QUEUE_FLUSH, params, m.id.toString())
        if (result != TextToSpeech.SUCCESS) {
            currentId = -1
            abandonFocus()
            emit(ShellMessages.speechError(m.id, "synthesis-failed"))
            return
        }
        showNotification()
    }

    private fun applyVoice(m: WebMessage.Speak) {
        val voice = m.voice?.let { name -> runCatching { tts.voices }.getOrNull()?.firstOrNull { it.name == name } }
        if (voice != null) {
            tts.voice = voice
            return
        }
        val locale = m.lang?.let { Locale.forLanguageTag(it) } ?: Locale.getDefault()
        if (tts.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) {
            tts.language = locale
        } else {
            tts.language = Locale.getDefault()
        }
    }

    private fun stop() {
        gapInterruptAt = 0L
        currentId = -1
        pendingSpeak = null
        if (ready) tts.stop()
        abandonFocus()
        scheduleHideNotification()
    }

    /**
     * Stop from outside the page (the audio taken by another app, the
     * notification's Stop): silence the engine and tell the page the
     * utterance was interrupted, so its Reader pauses where it is.
     */
    fun interrupt() {
        val id = currentId
        val pending = pendingSpeak
        // Between two pieces (one ended, the page's next is still on its way)
        // there is nothing to stop yet: refuse the piece that follows.
        val inGap = id < 0 && pending == null && notificationShown
        stop()
        cancelNotification()
        if (inGap) gapInterruptAt = SystemClock.uptimeMillis()
        if (id >= 0) emit(ShellMessages.speechError(id, "interrupted"))
        pending?.let { emit(ShellMessages.speechError(it.id, "interrupted")) }
    }

    private fun sendVoices() {
        voicesRequested = true
        if (!ready && !failed) return
        val list = if (!ready) {
            emptyList()
        } else {
            val defaultName = runCatching { tts.defaultVoice?.name }.getOrNull()
            runCatching { tts.voices }.getOrNull().orEmpty()
                .filter { !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
                .sortedBy { it.name }
                .map {
                    ShellVoice(
                        name = it.name,
                        lang = it.locale.toLanguageTag(),
                        localService = !it.isNetworkConnectionRequired,
                        isDefault = it.name == defaultName,
                    )
                }
        }
        emit(ShellMessages.voices(list))
    }

    /** The page went away (reload, navigation): stop speaking for it. */
    fun reset() = stop()

    fun shutdown() {
        currentId = -1
        runCatching { tts.stop() }
        runCatching { tts.shutdown() }
        abandonFocus()
        cancelNotification()
        if (active === this) active = null
    }

    // Progress callbacks arrive on a binder thread; hop to main and drop the
    // ones of an utterance that is no longer current.
    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = post(utteranceId) { ShellMessages.speechStart(it) }

        override fun onDone(utteranceId: String?) = post(utteranceId, finished = true) { ShellMessages.speechEnd(it) }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            // Requested by the page (cancel / pause / the next utterance): nothing to report.
        }

        @Deprecated("Superseded by onError(String?, Int)")
        override fun onError(utteranceId: String?) =
            post(utteranceId, finished = true) { ShellMessages.speechError(it, "synthesis-failed") }

        override fun onError(utteranceId: String?, errorCode: Int) =
            post(utteranceId, finished = true) { ShellMessages.speechError(it, errorName(errorCode)) }

        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) =
            post(utteranceId) { ShellMessages.speechBoundary(it, start) }
    }

    private fun post(utteranceId: String?, finished: Boolean = false, script: (Long) -> String) {
        val id = utteranceId?.toLongOrNull() ?: return
        main.post {
            if (id != currentId) return@post
            if (finished) {
                currentId = -1
                abandonFocus()
                scheduleHideNotification()
            }
            emit(script(id))
        }
    }

    private fun errorName(code: Int): String = when (code) {
        TextToSpeech.ERROR_NETWORK, TextToSpeech.ERROR_NETWORK_TIMEOUT -> "network"
        TextToSpeech.ERROR_NOT_INSTALLED_YET -> "language-unavailable"
        TextToSpeech.ERROR_INVALID_REQUEST -> "invalid-argument"
        TextToSpeech.ERROR_OUTPUT -> "audio-hardware"
        TextToSpeech.ERROR_SERVICE -> "synthesis-unavailable"
        else -> "synthesis-failed"
    }

    private val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    // Losing the focus (a call ringing, another app starting to play) stops
    // the voice. A loss that only asks us to duck (a navigation prompt, a
    // notification sound) is ignored: nothing ducks the engine's speech, so the
    // other sound plays over it briefly, as before this listener existed.
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                main.post { if (currentId >= 0 || pendingSpeak != null) interrupt() }
            else -> Unit
        }
    }

    /** False when the focus is refused (a call is under way). */
    private fun requestFocus(): Boolean {
        if (focusRequest != null) return true
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener(focusListener, main)
            .build()
        if (audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_FAILED) return false
        focusRequest = request
        return true
    }

    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    // ---- the notification while speaking ----------------------------------------
    //
    // Shown from the first utterance and kept across the short gaps between
    // the Reader's pieces; hidden a moment after the last one ends or a stop.

    private fun showNotification() {
        active = this
        main.removeCallbacks(hideNotification)
        if (notificationShown) return
        if (appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        notifications.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManager.IMPORTANCE_LOW)
                .setName(appContext.getString(R.string.speech_channel)).build(),
        )
        val stop = PendingIntent.getBroadcast(
            appContext, 0,
            Intent(appContext, SpeechStopReceiver::class.java).setAction(SpeechStopReceiver.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val open = appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)?.let {
            PendingIntent.getActivity(appContext, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val notification = NotificationCompat.Builder(appContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_ara)
            .setContentTitle(appContext.getString(R.string.speech_notification_title))
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setDeleteIntent(stop)
            .addAction(0, appContext.getString(R.string.speech_stop), stop)
            .build()
        runCatching { notifications.notify(NOTIFICATION_ID, notification) }
            .onSuccess { notificationShown = true }
    }

    private fun scheduleHideNotification() {
        main.removeCallbacks(hideNotification)
        if (notificationShown) main.postDelayed(hideNotification, HIDE_DELAY_MS)
    }

    private fun cancelNotification() {
        main.removeCallbacks(hideNotification)
        if (!notificationShown) return
        notificationShown = false
        runCatching { notifications.cancel(NOTIFICATION_ID) }
    }

    companion object {
        private const val CHANNEL = "read-aloud"
        const val NOTIFICATION_ID = 0x5EAD
        private const val HIDE_DELAY_MS = 2_000L

        /** The instance speaking now, for the notification's Stop (main thread only). */
        var active: NativeSpeech? = null
            private set
    }
}
