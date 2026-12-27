package os.retinue.ara

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import os.retinue.ara.apps.ReminderRuntime
import os.retinue.ara.data.AraStore
import os.retinue.ara.data.DeviceWebSettings
import os.retinue.ara.health.HealthSyncRuntime
import os.retinue.ara.keyboard.KeyboardRuntime
import os.retinue.ara.update.UpdateRuntime
import os.retinue.ara.wake.WakeClips
import os.retinue.ara.wake.WakeModelFiles
import os.retinue.ara.wake.WakeRuntime
import os.retinue.ara.wake.WakeTargets

/**
 * Process start: wake detection, the updater and health sync follow the stored
 * settings for as long as the process lives (the activity and the wake service
 * come and go).
 */
class AraApp : Application() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        WakeRuntime.init(this)
        WakeClips.init(this)
        UpdateRuntime.init(this)
        HealthSyncRuntime.init(this)
        KeyboardRuntime.init(this)
        ReminderRuntime.init(this)
        val store = AraStore(this)
        // The one phrase model of earlier builds joins the library first, and stays the one its endpoints listen for.
        val migrated = WakeModelFiles.migrateLegacy(this)
        // What every window's wake card shows of the models, from the start.
        WakeModelFiles.refreshState(this)
        scope.launch {
            if (migrated != null) {
                // The earlier file goes only once the choice is stored; a failure here must not stop the settings below.
                runCatching { store.adoptLegacyWakeModel(migrated) }
                    .onSuccess { WakeModelFiles.legacyAdopted(this@AraApp) }
            }
            launch {
                store.settings
                    .map {
                        TeachConfig(
                            it.teachWake, it.teachWakeUrl, it.certificateAlias, it.teachWakeKeepHours,
                            it.deviceWebSettings[DeviceWebSettings.NO_SPEECH_KEY]?.toLongOrNull()?.coerceIn(2_000L, 30_000L) ?: 8_000L,
                        )
                    }
                    .distinctUntilChanged()
                    .collect { c -> WakeClips.configure(c.on, c.url, c.alias, c.keepHours, c.noSpeechMs) }
            }
            store.settings
                // Each instance shown or working in the background listens for its own phrase.
                .map { WakeTargets.of(it) }
                .distinctUntilChanged()
                .collect { WakeRuntime.configure(it) }
        }
    }
}

/** What "Teach wake word" depends on (WakeClips.configure). */
private data class TeachConfig(val on: Boolean, val url: String, val alias: String?, val keepHours: Int, val noSpeechMs: Long)
