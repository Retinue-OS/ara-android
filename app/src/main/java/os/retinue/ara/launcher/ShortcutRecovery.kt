package os.retinue.ara.launcher

import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Whether a pinned shortcut can still be started, as far as the launcher can
 * tell. Only [Missing] and [Disabled] mark an entry broken: [NoAccess] (Ara is
 * not the default home app, or the user is locked) says nothing about the
 * shortcut, and it comes back on its own once Ara is home again.
 */
enum class ShortcutState {
    Ok,

    /** The app that made it no longer publishes it (removed, or its data cleared). */
    Missing,

    /** Still pinned, but the app disabled it. */
    Disabled,

    /** The shortcut host permission is not Ara's right now: unknown. */
    NoAccess,

    ;

    val broken: Boolean get() = this == Missing || this == Disabled
}

/**
 * Finding a web address in what a launcher is shown of a shortcut. Android
 * strips the intent from the ShortcutInfo a launcher receives, so the start
 * URL of an installed web app is not there to read; but browsers derive the
 * shortcut's id, and sometimes extras, from it. Whatever of that is an
 * absolute http(s) URL is taken; nothing is guessed.
 */
object ShortcutUrls {

    private val URL_IN_TEXT = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

    /**
     * The first web address among [candidates] (the shortcut's id, its locus
     * id, its extras' string values, in that order): a candidate that is a
     * URL itself, else one found inside it. Null when there is none.
     */
    fun find(candidates: List<String?>): String? {
        for (c in candidates) {
            val text = c?.trim().orEmpty()
            if (text.isEmpty()) continue
            normalize(text)?.let { return it }
            URL_IN_TEXT.find(text)?.value?.let { normalize(it) }?.let { return it }
        }
        return null
    }

    /**
     * [raw] as an absolute http(s) URL with a host, trimmed; a bare host such as
     * `example.org/app` gets `https://`. Null for anything else (another scheme,
     * no host, unparsable), so a typo never becomes something Android would
     * hand to an arbitrary app.
     */
    fun normalize(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty() || text.any { it.isWhitespace() }) return null
        val withScheme = if (text.contains("://")) text else "https://$text"
        val uri = try {
            URI(withScheme)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host ?: return null
        if (host.isEmpty() || !host.contains('.') && host != "localhost") return null
        return withScheme
    }
}

/**
 * The web addresses of pinned shortcuts, by [LauncherEntry.Launchable.key]:
 * kept apart from the bar, since a web app only in All apps has no entry.
 * Stored as a JSON object of key → URL.
 */
object ShortcutUrlStore {

    /** How many are kept; far more web apps than anyone pins. */
    const val MAX = 500

    fun encode(urls: Map<String, String>): String =
        JsonObject(urls.mapValues { JsonPrimitive(it.value) }).toString()

    /** The stored form read back; anything unreadable, or not a web address, is dropped. */
    fun decode(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val obj = try {
            Json.parseToJsonElement(raw) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return emptyMap()
        return obj.mapNotNull { (k, v) ->
            (v as? JsonPrimitive)?.contentOrNull?.let { ShortcutUrls.normalize(it) }?.let { k to it }
        }.toMap()
    }

    /** [urls] with [key] set to [url] (null or blank removes it), trimmed to [MAX]. */
    fun with(urls: Map<String, String>, key: String, url: String?): Map<String, String> {
        val updated = if (url.isNullOrBlank()) urls - key else (urls - key) + (key to url)
        // A LinkedHashMap keeps insertion order: the oldest go first.
        return if (updated.size <= MAX) updated else updated.entries.drop(updated.size - MAX).associate { it.key to it.value }
    }
}

/** The launcher's edits for broken shortcuts — pure, so they are unit-tested. */
object ShortcutRecovery {

    /** A label as compared when matching a reinstalled web app to the entry it replaces. */
    fun sameLabel(a: String, b: String): Boolean =
        a.trim().isNotEmpty() && a.trim().equals(b.trim(), ignoreCase = true)

    /**
     * The web-app entries (on the bar and in folders) a new pin of
     * [packageName] labelled [label] may replace: same browser, same name. The
     * caller keeps only one whose shortcut is gone.
     */
    fun candidates(config: LauncherConfig, packageName: String, label: String): List<LauncherEntry.Shortcut> =
        shortcuts(config).filter { it.packageName == packageName && sameLabel(it.label, label) }.distinctBy { it.key }

    /**
     * [config] with every entry for [old]'s shortcut (on the bar and in
     * folders) now starting [shortcutId] instead, in place: same id, label and
     * spot. Where the new shortcut is already there too, the old entry goes.
     */
    fun replaceShortcut(config: LauncherConfig, old: LauncherEntry.Shortcut, shortcutId: String): LauncherConfig {
        val oldKey = old.key
        val newKey = LauncherEntry.Launchable.shortcutKey(old.packageName, shortcutId)
        if (oldKey == newKey) return config
        val onBar = config.containsKey(newKey)
        val entries = config.entries.mapNotNull { entry ->
            when {
                entry is LauncherEntry.Shortcut && entry.key == oldKey -> if (onBar) null else entry.copy(shortcutId = shortcutId)
                entry is LauncherEntry.Folder && entry.containsKey(oldKey) -> entry.copy(
                    apps = entry.apps.mapNotNull {
                        when {
                            it !is LauncherEntry.Shortcut || it.key != oldKey -> it
                            entry.containsKey(newKey) -> null
                            else -> it.copy(shortcutId = shortcutId)
                        }
                    },
                )
                else -> entry
            }
        }
        return config.copy(entries = entries)
    }

    /**
     * Where Reinstall opens the browser: the stored address ([stored]); else
     * the address of the chamber app whose name is the entry's label (the
     * shown endpoint's apps, as [chamberUrls] label → URL); else null, which
     * opens the browser on its own start page.
     */
    fun reinstallUrl(label: String, stored: String?, chamberUrls: Map<String, String>): String? =
        stored?.takeIf { it.isNotBlank() }
            ?: chamberUrls.entries.firstOrNull { sameLabel(it.key, label) }?.value

    private fun shortcuts(config: LauncherConfig): List<LauncherEntry.Shortcut> =
        config.entries.flatMap { entry ->
            when (entry) {
                is LauncherEntry.Shortcut -> listOf(entry)
                is LauncherEntry.Folder -> entry.apps.filterIsInstance<LauncherEntry.Shortcut>()
                else -> emptyList()
            }
        }
}
