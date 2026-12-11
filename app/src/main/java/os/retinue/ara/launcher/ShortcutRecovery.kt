package os.retinue.ara.launcher

import java.net.URI
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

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
 * Ara's own record of a web app pinned to it: what it is called, which
 * browser made it, its shortcut and, when known, its web address. Kept apart
 * from the bar (a web app only in All apps has no entry there) and apart from
 * Android's list of pinned shortcuts, from which a shortcut the browser
 * removed simply disappears: the record is what keeps such a web app listed,
 * badged and reinstallable.
 */
@Serializable
data class WebAppRecord(
    val label: String,
    val packageName: String,
    val shortcutId: String,
    val url: String? = null,
) {
    val key: String get() = LauncherEntry.Launchable.shortcutKey(packageName, shortcutId)
}

/** The stored form of the [WebAppRecord]s: a JSON array, read forgivingly. */
object WebAppRecords {

    /** How many are kept; far more web apps than anyone pins. */
    const val MAX = 500

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(records: List<WebAppRecord>): String =
        JsonArray(records.map { json.encodeToJsonElement(WebAppRecord.serializer(), it) }).toString()

    /** Read back; an unreadable record is dropped, an address that is no web address cleared. */
    fun decode(raw: String?): List<WebAppRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = try {
            json.parseToJsonElement(raw) as? JsonArray
        } catch (_: IllegalArgumentException) {
            null
        } ?: return emptyList()
        return array.mapNotNull { element ->
            runCatching { json.decodeFromJsonElement(WebAppRecord.serializer(), element) }.getOrNull()
                ?.let { it.copy(url = it.url?.let(ShortcutUrls::normalize)) }
        }.distinctBy { it.key }
    }

    /**
     * [records] with [record] in it: a new one appended, a known one (by key)
     * updated in place. An address it lacks keeps the stored one. Trimmed to
     * the [MAX] newest.
     */
    fun with(records: List<WebAppRecord>, record: WebAppRecord): List<WebAppRecord> {
        val i = records.indexOfFirst { it.key == record.key }
        val updated = if (i < 0) {
            records + record
        } else {
            val merged = record.copy(url = record.url ?: records[i].url)
            if (merged == records[i]) return records
            records.toMutableList().also { it[i] = merged }
        }
        return if (updated.size <= MAX) updated else updated.drop(updated.size - MAX)
    }

    /** [records] with the address of [key] set to [url] (null clears it); an unknown key changes nothing. */
    fun withUrl(records: List<WebAppRecord>, key: String, url: String?): List<WebAppRecord> =
        records.map { if (it.key == key) it.copy(url = url) else it }

    fun without(records: List<WebAppRecord>, key: String): List<WebAppRecord> = records.filterNot { it.key == key }

    /** [records] without those of [packageNames] (an uninstalled browser takes its web apps along). */
    fun withoutPackages(records: List<WebAppRecord>, packageNames: Set<String>): List<WebAppRecord> =
        records.filterNot { it.packageName in packageNames }

    /**
     * The web apps All apps lists: those Android reports pinned ([pinned], as
     * (label, package, id)), and the recorded ones it no longer reports, which
     * the browser removed. Each once, Android's label first.
     */
    fun listed(pinned: List<WebAppRecord>, records: List<WebAppRecord>): List<WebAppRecord> {
        val keys = pinned.mapTo(mutableSetOf()) { it.key }
        return pinned + records.filterNot { it.key in keys }
    }
}

/** The launcher's edits for broken shortcuts — pure, so they are unit-tested. */
object ShortcutRecovery {

    /** A label as compared when matching a reinstalled web app to the entry it replaces. */
    fun sameLabel(a: String, b: String): Boolean =
        a.trim().isNotEmpty() && a.trim().equals(b.trim(), ignoreCase = true)

    /**
     * The web apps a new pin of [packageName] labelled [label] may replace:
     * same browser, same name, on the bar, in folders or only recorded (All
     * apps). The caller keeps only one whose shortcut is gone.
     */
    fun candidates(
        config: LauncherConfig,
        records: List<WebAppRecord>,
        packageName: String,
        label: String,
    ): List<WebAppRecord> =
        (shortcuts(config).map { WebAppRecord(it.label, it.packageName, it.shortcutId) } + records)
            .filter { it.packageName == packageName && sameLabel(it.label, label) }
            .distinctBy { it.key }

    /**
     * [config] with every entry for [old]'s shortcut (on the bar and in
     * folders) now starting [shortcutId] instead, in place: same id, label and
     * spot. Where the new shortcut is already there too, the old entry goes.
     */
    fun replaceShortcut(config: LauncherConfig, old: WebAppRecord, shortcutId: String): LauncherConfig {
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
