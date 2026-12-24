package os.retinue.ara.web

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat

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
        // A notification left over from a process that died while speaking has
        // no instance behind it; it is ongoing, so remove it here (a second
        // cancel after interrupt() is harmless).
        NotificationManagerCompat.from(context).cancel(NativeSpeech.NOTIFICATION_ID)
    }

    companion object {
        const val ACTION_STOP = "os.retinue.ara.action.STOP_SPEAKING"
    }
}
