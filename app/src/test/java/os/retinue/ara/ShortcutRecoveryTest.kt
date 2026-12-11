package os.retinue.ara

import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import os.retinue.ara.launcher.FolderKind
import os.retinue.ara.launcher.LauncherConfig
import os.retinue.ara.launcher.LauncherEntry
import os.retinue.ara.launcher.ShortcutRecovery
import os.retinue.ara.launcher.ShortcutState
import os.retinue.ara.launcher.ShortcutUrls
import os.retinue.ara.launcher.WebAppRecord
import os.retinue.ara.launcher.WebAppRecords

class ShortcutRecoveryTest {

    private val edge = "com.microsoft.emmx"
    private val notes = LauncherEntry.Shortcut("s1", "Notes", edge, "old-notes")
    private val mail = LauncherEntry.Shortcut("s2", "Mail", edge, "mail-1")
    private val chromeNotes = LauncherEntry.Shortcut("s3", "Notes", "com.android.chrome", "c-notes")
    private val notesInFolder = LauncherEntry.Shortcut("s4", "Notes", edge, "old-notes")
    private val work = LauncherEntry.Folder("f1", "Work", FolderKind.General, apps = listOf(mail, notesInFolder))
    private val bar = LauncherConfig.DEFAULT.add(notes).add(chromeNotes).add(work)

    @Test
    fun onlyMissingOrDisabledCountsAsBroken() {
        assertTrue(ShortcutState.Missing.broken)
        assertTrue(ShortcutState.Disabled.broken)
        assertTrue(!ShortcutState.Ok.broken)
        // Not being the home app says nothing about the shortcut.
        assertTrue(!ShortcutState.NoAccess.broken)
    }

    private fun rec(s: LauncherEntry.Shortcut, url: String? = null) = WebAppRecord(s.label, s.packageName, s.shortcutId, url)

    @Test
    fun candidatesAreTheSameBrowserAndNameOnly() {
        val found = ShortcutRecovery.candidates(bar, emptyList(), edge, "  notes ")
        // The bar's entry and the folder's are the same shortcut: one candidate.
        assertEquals(listOf(rec(notes)), found)
        assertTrue(ShortcutRecovery.candidates(bar, emptyList(), edge, "Calendar").isEmpty())
        assertTrue(ShortcutRecovery.candidates(bar, emptyList(), edge, " ").isEmpty())
    }

    @Test
    fun aWebAppOnlyInAllAppsIsACandidateToo() {
        val calendar = WebAppRecord("Calendar", edge, "old-cal", "https://cal.example.org/")
        assertEquals(listOf(calendar), ShortcutRecovery.candidates(bar, listOf(calendar), edge, "calendar"))
        // On the bar and recorded: still one.
        assertEquals(1, ShortcutRecovery.candidates(bar, listOf(rec(notes, "https://n.example/")), edge, "Notes").size)
        // Replacing one that is on no bar changes no bar.
        assertEquals(bar.entries, ShortcutRecovery.replaceShortcut(bar, calendar, "new-cal").entries)
    }

    @Test
    fun aReinstalledWebAppKeepsItsSpots() {
        val after = ShortcutRecovery.replaceShortcut(bar, rec(notes), "new-notes")
        assertEquals(bar.entries.map { it.id }, after.entries.map { it.id })
        val onBar = after.entries.first { it.id == "s1" } as LauncherEntry.Shortcut
        assertEquals("new-notes", onBar.shortcutId)
        assertEquals("Notes", onBar.label)
        val inFolder = after.folder("f1")!!.apps.map { it.id to (it as LauncherEntry.Shortcut).shortcutId }
        assertEquals(listOf("s2" to "mail-1", "s4" to "new-notes"), inFolder)
        // Chrome's Notes is another web app.
        assertSame(chromeNotes, after.entries.first { it.id == "s3" })
    }

    @Test
    fun aReinstalledWebAppAlreadyPlacedDropsTheOldEntry() {
        val again = LauncherEntry.Shortcut("s5", "Notes", edge, "new-notes")
        val withBoth = bar.add(again).updateFolder("f1") { it.add(again.copy(id = "s6")) }
        val after = ShortcutRecovery.replaceShortcut(withBoth, rec(notes), "new-notes")
        assertTrue(after.entries.none { it.id == "s1" })
        assertEquals(listOf("s2", "s6"), after.folder("f1")!!.apps.map { it.id })
    }

    @Test
    fun theSameShortcutChangesNothing() {
        assertSame(bar, ShortcutRecovery.replaceShortcut(bar, rec(notes), "old-notes"))
    }

    @Test
    fun urlsAreFoundInIdsAndExtrasButNeverGuessed() {
        assertEquals("https://notes.example.org/app/", ShortcutUrls.find(listOf("https://notes.example.org/app/")))
        assertEquals(
            "https://notes.example.org/start?x=1",
            ShortcutUrls.find(listOf("12345", null, "webapp:https://notes.example.org/start?x=1")),
        )
        assertNull(ShortcutUrls.find(listOf("8f3a9c2e", null, "Notes")))
        assertNull(ShortcutUrls.find(emptyList()))
    }

    @Test
    fun onlyWebAddressesAreAccepted() {
        assertEquals("https://example.org/app", ShortcutUrls.normalize(" example.org/app "))
        assertEquals("http://example.org", ShortcutUrls.normalize("http://example.org"))
        assertNull(ShortcutUrls.normalize("intent://x#Intent;end"))
        assertNull(ShortcutUrls.normalize("javascript:alert(1)"))
        assertNull(ShortcutUrls.normalize("file:///sdcard/x.html"))
        assertNull(ShortcutUrls.normalize("notes"))
        assertNull(ShortcutUrls.normalize("https://exa mple.org"))
        assertNull(ShortcutUrls.normalize(""))
    }

    @Test
    fun reinstallUsesTheStoredAddressElseAChamberAppOfThatName() {
        val chamber = mapOf("Training" to "https://ara.example.org/apps/health/training/")
        assertEquals("https://x.example/", ShortcutRecovery.reinstallUrl("Training", "https://x.example/", chamber))
        assertEquals("https://ara.example.org/apps/health/training/", ShortcutRecovery.reinstallUrl("training", null, chamber))
        assertNull(ShortcutRecovery.reinstallUrl("Notes", null, chamber))
    }

    @Test
    fun recordsRoundTripAndDropWhatIsNoWebAddress() {
        val records = WebAppRecords.with(emptyList(), rec(notes, "https://notes.example.org/"))
        val withBad = records + WebAppRecord("X", edge, "x", "javascript:alert(1)")
        assertEquals(records + WebAppRecord("X", edge, "x", null), WebAppRecords.decode(WebAppRecords.encode(withBad)))
        assertEquals(emptyList(), WebAppRecords.decode("not json"))
        assertEquals(emptyList(), WebAppRecords.decode(null))
    }

    @Test
    fun aRecordKeepsItsAddressUnlessGivenOne() {
        val records = WebAppRecords.with(emptyList(), rec(notes, "https://a.example/"))
        // Re-recorded without an address (Android's list read again): the address stays.
        assertEquals("https://a.example/", WebAppRecords.with(records, rec(notes)).single().url)
        assertEquals("https://b.example/", WebAppRecords.with(records, rec(notes, "https://b.example/")).single().url)
        assertNull(WebAppRecords.withUrl(records, notes.key, null).single().url)
        assertEquals(emptyList(), WebAppRecords.without(records, notes.key))
        assertEquals(emptyList(), WebAppRecords.withoutPackages(records, setOf(edge)))
    }

    @Test
    fun allAppsKeepsWebAppsTheBrowserRemoved() {
        val pinned = listOf(rec(mail))
        val records = listOf(rec(notes, "https://n.example/"), WebAppRecord("Mail (old name)", edge, "mail-1"))
        // Mail is pinned (Android's label wins); Notes is gone from Android's list but stays listed.
        assertEquals(listOf(rec(mail), rec(notes, "https://n.example/")), WebAppRecords.listed(pinned, records))
    }

    @Test
    fun recordsKeepTheNewest() {
        var records = emptyList<WebAppRecord>()
        for (i in 0..WebAppRecords.MAX) records = WebAppRecords.with(records, WebAppRecord("W$i", edge, "id$i"))
        assertEquals(WebAppRecords.MAX, records.size)
        assertTrue(records.none { it.shortcutId == "id0" })
        assertTrue(records.any { it.shortcutId == "id${WebAppRecords.MAX}" })
    }
}
