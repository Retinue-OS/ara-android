package os.retinue.ara.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import os.retinue.ara.health.HealthSyncLogic
import os.retinue.ara.health.HealthSyncState
import os.retinue.ara.health.SyncResult
import os.retinue.ara.launcher.AppRecency
import os.retinue.ara.launcher.LauncherCodec
import os.retinue.ara.launcher.LauncherConfig
import os.retinue.ara.launcher.WebAppRecord
import os.retinue.ara.launcher.WebAppRecords
import os.retinue.ara.update.UpdateChannel

// The same store file the voice client used, so the base URL and the
// certificate alias carry over an update; its other keys are simply ignored.
private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "ara")

/**
 * The single persistence surface: shell settings (the endpoints as JSON, see
 * [EndpointCodec]), the launcher bar (as JSON, see [LauncherCodec]), when Ara
 * last launched each app (see [AppRecency]) and the health sync state.
 *
 * Endpoints replaced the one base URL and certificate alias of earlier builds:
 * until the endpoint list is written once, those two keys are read as the
 * first endpoint, and every write of the list mirrors the current endpoint
 * back into them, so an older build still finds its server.
 */
class AraStore(context: Context) {

    private val store = context.applicationContext.dataStore

    val settings: Flow<ShellSettings> = store.data.map { p ->
        val endpoints = endpointsOf(p)
        ShellSettings(
            endpoints = endpoints.endpoints,
            currentEndpointId = endpoints.currentId,
            autoUpdate = p[K.autoUpdate] ?: false,
            updateChannel = UpdateChannel.fromKey(p[K.updateChannel]),
            splitLaunch = p[K.splitLaunch] ?: false,
            fullScreenApps = p[K.fullScreenApps] ?: emptySet(),
            keepSplitInRecents = p[K.keepSplitInRecents] ?: false,
            deviceWebSettings = DeviceWebSettings.decode(p[K.deviceWebSettings]),
            teachWake = p[K.teachWake] ?: false,
            teachWakeUrl = p[K.teachWakeUrl] ?: "",
            teachWakeKeepHours = p[K.teachWakeKeepHours] ?: 24,
        )
    }

    /**
     * When the update channel was last checked, in epoch ms (0 for never), as
     * long as that check was this build's ([build]): after an update, the new
     * build checks afresh. State, not a setting.
     */
    fun updateCheckedAt(build: String): Flow<Long> = store.data.map { p ->
        if (p[K.updateCheckedBy] == build) p[K.updateCheckedAt] ?: 0L else 0L
    }

    /** Health Connect sync: its two settings and its state (see HealthSyncRuntime). */
    val healthSync: Flow<HealthSyncState> = store.data.map { healthSyncOf(it) }

    /**
     * Set one of the dashboard's per-device preferences (null removes it).
     * False when [DeviceWebSettings] refuses the change; nothing is stored then.
     */
    suspend fun setDeviceWebSetting(key: String, value: String?): Boolean {
        var accepted = false
        edit { p ->
            val after = DeviceWebSettings.apply(DeviceWebSettings.decode(p[K.deviceWebSettings]), key, value) ?: return@edit
            accepted = true
            p[K.deviceWebSettings] = DeviceWebSettings.encode(after)
        }
        return accepted
    }

    val launcher: Flow<LauncherConfig> = store.data.map { p -> LauncherCodec.decode(p[K.launcher]) }

    /** When Ara last launched each app or web app (by [os.retinue.ara.launcher.LauncherEntry.Launchable.key], epoch ms). */
    val launches: Flow<Map<String, Long>> = store.data.map { p -> AppRecency.decode(p[K.launches]) }

    suspend fun settingsNow(): ShellSettings = settings.first()

    /**
     * Apply [change] to the stored endpoints atomically (no lost updates
     * between edits) and return the result. The current endpoint's base URL
     * and certificate alias are mirrored into the legacy keys.
     */
    suspend fun updateEndpoints(change: (EndpointSet) -> EndpointSet): EndpointSet {
        var after = EndpointSet.EMPTY
        edit { p ->
            after = change(endpointsOf(p))
            p[K.endpoints] = EndpointCodec.encode(after.endpoints)
            p.putOrRemove(K.currentEndpoint, after.currentId)
            val current = after.current
            p.putOrRemove(K.baseUrl, current?.baseUrl?.trim()?.takeIf { it.isNotEmpty() })
            p.putOrRemove(K.certAlias, current?.certificateAlias)
        }
        return after
    }

    private fun endpointsOf(p: Preferences): EndpointSet {
        val list = EndpointCodec.decode(p[K.endpoints]) ?: EndpointCodec.legacy(p[K.baseUrl], p[K.certAlias])
        return EndpointSet(EndpointCodec.withLegacyWake(list, legacyWake(p)), p[K.currentEndpoint])
    }

    /**
     * The one device-wide wake setting of builds before per-instance wake
     * phrases: what an endpoint without its own starts with. Mode and
     * threshold, and from the builds that had the model library and one
     * choice for the phone, the phrase model chosen. The keys stay, so an
     * older build still finds its setting.
     */
    private fun legacyWake(p: Preferences): EndpointWake =
        EndpointCodec.legacyWake(p[K.wakeMode], p[K.wakeThreshold], p[K.wakeModel])

    /**
     * The wake phrase of the endpoint [id] on this phone: [change] applied to
     * what it has. Returns the endpoints after it (without [id] in them when
     * it was removed meanwhile: nothing is changed then).
     */
    suspend fun updateEndpointWake(id: String, change: (EndpointWake) -> EndpointWake): EndpointSet =
        updateEndpoints { set -> set.update(id) { e -> e.copy(wake = change(e.wake ?: EndpointWake.OFF)) } }

    /**
     * The one phrase file of earlier builds has joined the model library as
     * [id] (WakeModelFiles.migrateLegacy): whoever listened with it goes on
     * doing so. In one edit, so that the earlier file can go once this
     * returns: the device-wide choice, also over one stored already (which
     * is older than the file), for the endpoints without a wake of their own
     * ([legacyWake]); and the endpoints that have one, and no model yet (see
     * [EndpointCodec.adoptingLegacyWakeModel], which decides both). Repeating
     * it changes nothing.
     */
    suspend fun adoptLegacyWakeModel(id: String) = edit { p ->
        val (choice, list) = EndpointCodec.adoptingLegacyWakeModel(EndpointCodec.decode(p[K.endpoints]), id)
        p[K.wakeModel] = choice
        if (list != null) p[K.endpoints] = EndpointCodec.encode(list)
    }

    /**
     * The phrase model [modelId] is about to be deleted: the endpoint shown
     * lets go of it, unless another endpoint uses it too. Then nothing
     * changes and those endpoints' names are returned: the model must stay.
     * Checked and stored in one edit ([EndpointSet.releasingWakeModel]).
     */
    suspend fun releaseWakeModel(modelId: String): List<String> {
        var users = emptyList<String>()
        updateEndpoints { set ->
            users = set.otherUsersOfWakeModel(modelId).map { EndpointLabels.label(it, set.endpoints) }
            set.releasingWakeModel(modelId) ?: set
        }
        return users
    }

    suspend fun setAutoUpdate(on: Boolean) = edit { it[K.autoUpdate] = on }

    suspend fun setUpdateChannel(channel: UpdateChannel) = edit { it[K.updateChannel] = channel.key }

    suspend fun setSplitLaunch(on: Boolean) = edit { it[K.splitLaunch] = on }

    suspend fun setTeachWake(on: Boolean) = edit { it[K.teachWake] = on }

    suspend fun setTeachWakeUrl(url: String) = edit { it[K.teachWakeUrl] = url.trim() }

    suspend fun setTeachWakeKeepHours(hours: Int) = edit { it[K.teachWakeKeepHours] = hours }

    /** Store ([on]) or forget that [key] (a [os.retinue.ara.launcher.launchKey]) opens full screen. */
    suspend fun setOpensFullScreen(key: String, on: Boolean) = edit {
        val current = it[K.fullScreenApps] ?: emptySet()
        val updated = if (on) current + key else current - key
        if (updated != current) it[K.fullScreenApps] = updated
    }

    suspend fun setKeepSplitInRecents(on: Boolean) = edit { it[K.keepSplitInRecents] = on }

    suspend fun setUpdateCheckedAt(epochMs: Long, build: String) = edit {
        it[K.updateCheckedAt] = epochMs
        it[K.updateCheckedBy] = build
    }

    /**
     * Apply [change] to the stored launcher atomically (no lost updates between
     * edits). Returns the launcher before and after, so what an edit dropped
     * (a folder's custom icon) can be cleaned up.
     */
    suspend fun updateLauncher(change: (LauncherConfig) -> LauncherConfig): Pair<LauncherConfig, LauncherConfig> {
        var before = LauncherConfig.DEFAULT
        var after = LauncherConfig.DEFAULT
        edit {
            before = LauncherCodec.decode(it[K.launcher])
            after = change(before)
            it[K.launcher] = LauncherCodec.encode(after)
        }
        return before to after
    }

    /** Ara's record of every web app pinned to it (see [WebAppRecord]). */
    val webApps: Flow<List<WebAppRecord>> = store.data.map { p -> WebAppRecords.decode(p[K.webApps]) }

    /** Apply [change] to the web-app records atomically. */
    suspend fun updateWebApps(change: (List<WebAppRecord>) -> List<WebAppRecord>) = edit {
        val before = WebAppRecords.decode(it[K.webApps])
        val after = change(before)
        if (after != before) it[K.webApps] = WebAppRecords.encode(after)
    }

    /** Ara launched [key] (an app or web app) at [at]. */
    suspend fun recordLaunch(key: String, at: Long) = edit {
        it[K.launches] = AppRecency.encode(AppRecency.recorded(AppRecency.decode(it[K.launches]), key, at))
    }

    /** Apply [change] to the stored health sync state atomically; returns the new state. */
    suspend fun updateHealthSync(change: (HealthSyncState) -> HealthSyncState): HealthSyncState {
        var after = HealthSyncState()
        edit {
            val s = change(healthSyncOf(it))
            after = s
            it[K.healthInterval] = s.intervalMinutes.coerceAtLeast(1)
            it[K.healthAuto] = s.autoOnResume
            it[K.healthLastSyncAt] = s.lastSyncAt
            it[K.healthLastAttemptAt] = s.lastAttemptAt
            it.putOrRemove(K.healthLastResult, s.lastResult?.key)
            it.putOrRemove(K.healthLastError, s.lastError)
            val count = s.lastCount
            if (count == null) it.remove(K.healthLastCount) else it[K.healthLastCount] = count
            it[K.healthTokens] = HealthSyncLogic.encodeTokens(s.tokens)
            // The one token of older builds now lives in the map.
            it.remove(K.healthToken)
            it.remove(K.healthTokenTypes)
            it.remove(K.healthTokenOrigin)
            it[K.healthPermissionsAsked] = s.permissionsAsked
            it[K.healthFailures] = s.failures
            it[K.healthBackoffUntil] = s.backoffUntil
            it.putOrRemove(K.healthBackoffOrigin, s.backoffOrigin)
            if (s.peers.isEmpty()) it.remove(K.healthPeers) else it[K.healthPeers] = HealthSyncLogic.encodePeers(s.peers)
        }
        return after
    }

    private fun healthSyncOf(p: Preferences) = HealthSyncState(
        intervalMinutes = (p[K.healthInterval] ?: HealthSyncLogic.DEFAULT_INTERVAL_MINUTES).coerceAtLeast(1),
        autoOnResume = p[K.healthAuto] ?: true,
        lastSyncAt = p[K.healthLastSyncAt] ?: 0L,
        lastAttemptAt = p[K.healthLastAttemptAt] ?: 0L,
        lastResult = SyncResult.fromKey(p[K.healthLastResult]),
        lastError = p[K.healthLastError],
        lastCount = p[K.healthLastCount],
        tokens = HealthSyncLogic.decodeTokens(p[K.healthTokens])
            ?: HealthSyncLogic.legacyTokens(p[K.healthToken], p[K.healthTokenTypes], p[K.healthTokenOrigin]),
        permissionsAsked = p[K.healthPermissionsAsked] ?: false,
        failures = p[K.healthFailures] ?: 0,
        backoffUntil = p[K.healthBackoffUntil] ?: 0L,
        backoffOrigin = p[K.healthBackoffOrigin],
        peers = HealthSyncLogic.decodePeers(p[K.healthPeers]),
    )

    private fun MutablePreferences.putOrRemove(key: Preferences.Key<String>, value: String?) {
        if (value == null) remove(key) else this[key] = value
    }

    private suspend fun edit(block: suspend (MutablePreferences) -> Unit) {
        store.edit(block)
    }

    private object K {
        /** The one base URL and certificate alias of builds before the endpoint list; mirrored from the current endpoint. */
        val baseUrl = stringPreferencesKey("base_url")
        val certAlias = stringPreferencesKey("certificate_alias")
        val endpoints = stringPreferencesKey("endpoints_json")
        val currentEndpoint = stringPreferencesKey("current_endpoint")
        val wakeMode = stringPreferencesKey("wake_mode")
        val wakeThreshold = floatPreferencesKey("wake_threshold")
        /**
         * The one phrase model chosen for the whole phone, by its id: written by the
         * builds that had the model library before each endpoint had its own choice
         * (Endpoint.wake), and by [adoptLegacyWakeModel]. Read only for endpoints
         * without a wake of their own ([legacyWake]).
         */
        val wakeModel = stringPreferencesKey("wake_model")
        val launcher = stringPreferencesKey("launcher_json")
        val launches = stringPreferencesKey("app_launches_json")
        val webApps = stringPreferencesKey("web_apps_json")
        val autoUpdate = booleanPreferencesKey("auto_update")
        val updateChannel = stringPreferencesKey("update_channel")
        val updateCheckedAt = longPreferencesKey("update_checked_at")
        val updateCheckedBy = stringPreferencesKey("update_checked_by")
        val splitLaunch = booleanPreferencesKey("split_launch")
        val teachWake = booleanPreferencesKey("teach_wake")
        val teachWakeUrl = stringPreferencesKey("teach_wake_url")
        val teachWakeKeepHours = intPreferencesKey("teach_wake_keep_hours")
        val fullScreenApps = stringSetPreferencesKey("full_screen_apps")
        val keepSplitInRecents = booleanPreferencesKey("keep_split_in_recents")
        val healthInterval = intPreferencesKey("health_interval_minutes")
        val healthAuto = booleanPreferencesKey("health_auto_on_resume")
        val healthLastSyncAt = longPreferencesKey("health_last_sync_at")
        val healthLastAttemptAt = longPreferencesKey("health_last_attempt_at")
        val healthLastResult = stringPreferencesKey("health_last_result")
        val healthLastError = stringPreferencesKey("health_last_error")
        val healthLastCount = intPreferencesKey("health_last_count")
        /** Each server's Changes token (JSON, origin → token; see [HealthSyncState.tokens]). */
        val healthTokens = stringPreferencesKey("health_changes_tokens_json")

        /** The one Changes token of builds before per-server tokens, with its types and origin: read once, then removed. */
        val healthToken = stringPreferencesKey("health_changes_token")
        val healthTokenTypes = stringPreferencesKey("health_changes_token_types")
        val healthTokenOrigin = stringPreferencesKey("health_changes_token_origin")
        val healthPermissionsAsked = booleanPreferencesKey("health_permissions_asked")
        val healthFailures = intPreferencesKey("health_failures")
        val healthBackoffUntil = longPreferencesKey("health_backoff_until")
        val healthBackoffOrigin = stringPreferencesKey("health_backoff_origin")

        /** The background servers' sync state (JSON, origin → PeerSync). */
        val healthPeers = stringPreferencesKey("health_background_json")

        /** The dashboard's per-device preferences (JSON, see [DeviceWebSettings]). */
        val deviceWebSettings = stringPreferencesKey("device_web_settings_json")
    }
}
