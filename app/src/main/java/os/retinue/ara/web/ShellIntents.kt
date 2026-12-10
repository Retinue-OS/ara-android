package os.retinue.ara.web

import android.app.Activity
import android.app.ActivityOptions
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.UserManager
import android.util.Log
import android.widget.Toast
import os.retinue.ara.R
import os.retinue.ara.launcher.LauncherEntry
import os.retinue.ara.launcher.LauncherLinks
import os.retinue.ara.launcher.LinkAction
import os.retinue.ara.shell.Route
import os.retinue.ara.shell.UrlRouter

/**
 * A window of the shell that may start things beside itself, in the other half
 * of split screen: the split-screen window (see SplitShellActivity). What
 * [ShellIntents] starts from it while [launchAdjacent] carries
 * FLAG_ACTIVITY_LAUNCH_ADJACENT, so the app opens next to the shell instead of
 * over it (and splits a full screen where Android supports that).
 */
interface SplitAware {
    val launchAdjacent: Boolean
}

/**
 * Everything the shell hands to Android: web links for the browser, other
 * schemes, sanitized `intent:` URLs, and launcher entries.
 */
object ShellIntents {

    private const val TAG = "ShellIntents"

    /** A start in the other half of split screen; Android honours the adjacent flag only for a new task. */
    private const val ADJACENT = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT

    /** Open an http(s) URL in the user's default browser. */
    fun openInBrowser(context: Context, url: String): Boolean = start(
        context,
        Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE),
    )

    /**
     * A non-http scheme from a page (`tel:`, `mailto:`, `geo:` …). A page's link
     * is held to what a browser may open: browsable activities only.
     */
    fun openExternal(context: Context, url: String): Boolean = startLink(context, url, fromPage = true)

    /**
     * An `intent:` URL, parsed with [Intent.URI_INTENT_SCHEME] and sanitized the
     * way Chrome does: browsable only, no explicit component or selector (a page
     * must not address a non-exported or arbitrary activity), and from a page
     * ([fromPage]) without any launch flags. When nothing handles it,
     * `browser_fallback_url` is honoured through [router].
     * Returns the fallback route the caller should carry out (Stay = load in view).
     */
    fun openIntentUrl(context: Context, url: String, router: UrlRouter, fromPage: Boolean = true): Route {
        val intent = try {
            Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
        } catch (e: Exception) {
            // URISyntaxException, but a crafted URL also gets NumberFormatException and others.
            Log.w(TAG, "bad intent URL", e)
            return Route.Block
        }
        val fallback = try {
            intent.getStringExtra("browser_fallback_url")
        } catch (e: Exception) {
            null
        }
        val launch = sanitize(intent, fromPage) && start(context, intent, toastOnFailure = false)
        if (launch) return Route.Block
        val route = router.fallback(fallback)
        if (route == Route.Block) toast(context)
        return route
    }

    /**
     * Make a parsed intent safe to start; false when it must not be started at
     * all (it points at a local file or a content URI).
     */
    private fun sanitize(intent: Intent, fromPage: Boolean): Boolean {
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.component = null
        intent.selector = null
        intent.clipData = null
        intent.flags = if (fromPage) {
            // A page sets no launch flags at all (task, history, URI grants), as in Chrome.
            0
        } else {
            // Never let a link grant itself access to our content.
            intent.flags and
                (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION).inv()
        }
        if (UrlRouter.isRefusedIntentData(intent.data?.scheme)) {
            Log.w(TAG, "refused intent data: ${intent.data?.scheme}")
            return false
        }
        return true
    }

    /**
     * Start a launcher entry; WebPage and chamber-app entries (they load in
     * the WebView) and folders (they open over the bar) are the caller's.
     */
    fun launch(
        context: Context,
        entry: LauncherEntry,
        router: UrlRouter,
        onShortcutGone: ((LauncherEntry.Shortcut) -> Unit)? = null,
    ): Route = when (entry) {
        is LauncherEntry.App -> {
            launchApp(context, entry.packageName, entry.activityName)
            Route.Block
        }
        is LauncherEntry.Shortcut -> {
            launchShortcut(context, entry.packageName, entry.shortcutId, onShortcutGone?.let { { it(entry) } })
            Route.Block
        }
        is LauncherEntry.Link -> {
            if (LauncherLinks.actionFor(entry.uri) == LinkAction.ParseIntent) {
                openIntentUrl(context, entry.uri, router, fromPage = false)
            } else {
                // The user's own entry: any handler, not only browsable ones.
                startLink(context, entry.uri, fromPage = false)
                Route.Block
            }
        }
        is LauncherEntry.WebPage, is LauncherEntry.ChamberApp, is LauncherEntry.Folder -> Route.Stay
    }

    fun launchApp(context: Context, packageName: String, activityName: String): Boolean {
        val explicit = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(packageName, activityName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        if (start(context, explicit, toastOnFailure = false)) return true
        // The activity moved in an update: fall back to the package's launch intent.
        val byPackage = context.packageManager.getLaunchIntentForPackage(packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (byPackage != null) start(context, byPackage) else {
            toast(context)
            false
        }
    }

    /**
     * Start a pinned shortcut through LauncherApps (the home app's privilege). A
     * shortcut that is gone (app uninstalled, shortcut removed or disabled) gets
     * [onGone] when given (the shell offers to reinstall it), else a toast: the
     * entry stays on the bar either way.
     */
    fun launchShortcut(context: Context, packageName: String, shortcutId: String, onGone: (() -> Unit)? = null): Boolean {
        val apps = context.getSystemService(LauncherApps::class.java)
        if (apps != null && context is Activity && adjacent(context) &&
            startShortcutAdjacent(context, apps, packageName, shortcutId)
        ) {
            return true
        }
        val failure = if (apps == null) {
            R.string.shortcut_unavailable
        } else {
            try {
                apps.startShortcut(packageName, shortcutId, null, null, Process.myUserHandle())
                return true
            } catch (e: ActivityNotFoundException) {
                R.string.shortcut_unavailable
            } catch (e: SecurityException) {
                // Only the default home app may start shortcuts.
                R.string.shortcut_not_home
            } catch (e: IllegalStateException) {
                // Thrown while the user is locked (before the first unlock after a reboot).
                val locked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == false
                Log.w(TAG, "could not start shortcut $packageName/$shortcutId", e)
                if (locked) R.string.shortcut_locked else R.string.shortcut_unavailable
            } catch (e: Exception) {
                Log.w(TAG, "could not start shortcut $packageName/$shortcutId", e)
                R.string.shortcut_unavailable
            }
        }
        if (failure == R.string.shortcut_unavailable && onGone != null) {
            onGone()
        } else {
            Toast.makeText(context, failure, Toast.LENGTH_SHORT).show()
        }
        return false
    }

    /**
     * Open [url] in the browser [packageName] (the one that made a web app),
     * there to install it again; without a URL, that browser's start page. Any
     * browser when that one cannot take it.
     */
    fun openForReinstall(context: Context, packageName: String, url: String?): Boolean {
        val intent = if (url != null) {
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(packageName)
        } else {
            context.packageManager.getLaunchIntentForPackage(packageName)
        }
        if (intent != null && start(context, intent, toastOnFailure = false)) return true
        return if (url != null) openInBrowser(context, url) else {
            toast(context)
            false
        }
    }

    /**
     * A shortcut beside the split-screen window. LauncherApps.startShortcut
     * takes no intent flags, but the shortcut's PendingIntent can be sent with
     * them. False when that is not possible; the caller then starts it the
     * usual way.
     */
    private fun startShortcutAdjacent(activity: Activity, apps: LauncherApps, packageName: String, shortcutId: String): Boolean =
        try {
            val pending = apps.getShortcutIntent(packageName, shortcutId, null, Process.myUserHandle())
            if (pending == null) {
                false
            } else {
                val options = ActivityOptions.makeBasic()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    // The shortcut's PendingIntent is not Ara's: Ara, in front, lends it the start.
                    options.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                }
                activity.startIntentSender(pending.intentSender, null, ADJACENT, ADJACENT, 0, options.toBundle())
                true
            }
        } catch (e: Exception) {
            // Not the home app, a locked user, a shortcut that is gone …: the usual start says why.
            Log.w(TAG, "could not start shortcut $packageName/$shortcutId beside the shell", e)
            false
        }

    private fun adjacent(context: Context): Boolean = (context as? SplitAware)?.launchAdjacent == true

    private fun startLink(context: Context, uri: String, fromPage: Boolean): Boolean {
        val parsed = Uri.parse(uri.trim())
        if (UrlRouter.isRefusedIntentData(parsed.scheme)) {
            toast(context)
            return false
        }
        val intent = when (LauncherLinks.actionFor(uri)) {
            LinkAction.Dial -> Intent(Intent.ACTION_DIAL, parsed)
            LinkAction.SendTo -> Intent(Intent.ACTION_SENDTO, parsed)
            LinkAction.ParseIntent -> return openIntentUrl(context, uri, UrlRouter(null), fromPage) == Route.Block
            LinkAction.View -> Intent(Intent.ACTION_VIEW, parsed).apply {
                if (fromPage) addCategory(Intent.CATEGORY_BROWSABLE)
            }
        }
        return start(context, intent)
    }

    private fun start(context: Context, intent: Intent, toastOnFailure: Boolean = true): Boolean {
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (adjacent(context)) intent.addFlags(ADJACENT)
        return try {
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            if (toastOnFailure) toast(context)
            false
        } catch (e: Exception) {
            // SecurityException, FileUriExposedException, a malformed intent …: never crash the shell.
            Log.w(TAG, "could not start: $intent", e)
            if (toastOnFailure) toast(context)
            false
        }
    }

    private fun toast(context: Context) {
        Toast.makeText(context, R.string.no_app_for_link, Toast.LENGTH_SHORT).show()
    }
}
