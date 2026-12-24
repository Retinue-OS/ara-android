package os.retinue.ara.web

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * The Stop action (and the swipe-away) of the notification shown while the
 * app reads aloud: silences the voice from the notification shade or the lock
 * screen. Not exported; only Ara's own PendingIntent reaches it.
 */
class SpeechStopReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STOP) return
        // Broadcasts are delivered on the main thread, as NativeSpeech requires.
        NativeSpeech.active?.interrupt()
    }

    companion object {
        const val ACTION_STOP = "os.retinue.ara.action.STOP_SPEAKING"
    }
}
