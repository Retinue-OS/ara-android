package os.retinue.ara.wake

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Deletes "Teach wake word" clips on time also while Ara's process is gone or
 * the phone sleeps: an alarm at the earliest expiry starts the process, whose
 * start reads the clips (WakeClips.init) and, once the settings are read,
 * deletes those whose time is up (WakeClips.configure). Inexact and without
 * the exact-alarm permission: a clip may stay a few minutes longer, never
 * days. The receiver keeps the process alive (goAsync) until that is done.
 */
class WakeClipsExpiry : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // Kept alive until the clips whose time is up are deleted and the list is
        // written: otherwise Android may end the process right after this returns.
        val pending = goAsync()
        WakeClips.pruneAndSettle(timeoutMs = 8_000L) { pending.finish() }
    }

    companion object {
        private const val ACTION = "os.retinue.ara.action.WAKE_CLIPS_EXPIRE"

        /** Arm the alarm for [atMs] (wall-clock); null cancels it. */
        fun schedule(context: Context, atMs: Long?) {
            val alarms = context.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, WakeClipsExpiry::class.java).setAction(ACTION),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            if (atMs == null) {
                alarms.cancel(pi)
                return
            }
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs.coerceAtLeast(System.currentTimeMillis() + 1_000L), pi)
        }
    }
}
