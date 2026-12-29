package os.retinue.ara.data

import os.retinue.ara.update.UpdateChannel

/**
 * The shell's device-local configuration. The one secret in it, an endpoint's
 * password, is stored sealed (see [Endpoint.secret] and [CredentialVault]);
 * the client certificate is referenced by its KeyChain alias only.
 */
data class ShellSettings(
    /** The Retinue servers this phone can show (see [Endpoint]). */
    val endpoints: List<Endpoint> = emptyList(),
    /** The endpoint the shell shows (see [EndpointSet.current]). */
    val currentEndpointId: String? = null,
    /** Check the update channel on its own and install what it offers (see UpdateRuntime). Off until the user turns it on. */
    val autoUpdate: Boolean = false,
    /** Which builds count as updates. */
    val updateChannel: UpdateChannel = UpdateChannel.Nightly,
    /**
     * A tap on the home screen opens the app in split screen, beside the
     * split-screen window (see SplitShellActivity), rather than full screen.
     */
    val splitLaunch: Boolean = false,
    /**
     * The apps, web apps and links (by [os.retinue.ara.launcher.launchKey])
     * the user chose to open full screen: a tap opens them that way even
     * while [splitLaunch] is on.
     */
    val fullScreenApps: Set<String> = emptySet(),
    /** The home screen keeps the split-screen window among the recent apps, ready to pair. */
    val keepSplitInRecents: Boolean = false,
    /**
     * The dashboard's per-device preferences, held for every endpoint (see
     * [DeviceWebSettings]). Read with the rest, so the page script a page
     * starts with always carries them: a page that found none there would
     * hand the app its own older values instead.
     */
    val deviceWebSettings: Map<String, String> = emptyMap(),
    /**
     * "Teach wake word": each wake's audio is kept for a while, and the user
     * may send it to the wake word generator project [teachWakeUrl] as right
     * or wrong (see os.retinue.ara.wake.WakeClips). Off until turned on.
     */
    val teachWake: Boolean = false,
    /** The generator project's page address (`https://…/#p/<project>`), as the user typed it. */
    val teachWakeUrl: String = "",
    /** How long its clips wait for an answer, in hours (one of os.retinue.ara.wake.WakeTeachLogic.KEEP_CHOICES). */
    val teachWakeKeepHours: Int = 24,
) {
    val endpointSet: EndpointSet get() = EndpointSet(endpoints, currentEndpointId)

    /** The endpoint the shell shows, or null when none is set up. */
    val current: Endpoint? get() = endpointSet.current

    /** What [endpoint] is to the phone now: shown, working in the background, or resting. */
    fun stateOf(endpoint: Endpoint): InstanceState = endpointSet.stateOf(endpoint)

    /** The current endpoint's base URL as the user typed it ("" for none). */
    val baseUrl: String get() = current?.baseUrl ?: ""

    /** The current endpoint's client certificate alias. */
    val certificateAlias: String? get() = current?.certificateAlias

    /** The normalized base URL of the current endpoint, or null when none is configured (or it is invalid). */
    val base: String? get() = current?.base

    companion object {
        const val DEFAULT_WAKE_THRESHOLD = EndpointWake.DEFAULT_THRESHOLD
    }
}
