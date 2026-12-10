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
import os.retinue.ara.launcher.ShortcutUrlStore
import os.retinue.ara.launcher.ShortcutUrls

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

    @Test
    fun candidatesAreTheSameBrowserAndNameOnly() {
        val found = ShortcutRecovery.candidates(bar, edge, "  notes ")
        // The bar's entry and the folder's are the same shortcut: one candidate.
        assertEquals(listOf(notes), found)
        assertTrue(ShortcutRecovery.candidates(bar, edge, "Calendar").isEmpty())
        assertTrue(ShortcutRecovery.candidates(bar, edge, " ").isEmpty())
    }

    @Test
    fun aReinstalledWebAppKeepsItsSpots() {
        val after = ShortcutRecovery.replaceShortcut(bar, notes, "new-notes")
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
        val after = ShortcutRecovery.replaceShortcut(withBoth, notes, "new-notes")
        assertTrue(after.entries.none { it.id == "s1" })
        assertEquals(listOf("s2", "s6"), after.folder("f1")!!.apps.map { it.id })
    }

    @Test
    fun theSameShortcutChangesNothing() {
        assertSame(bar, ShortcutRecovery.replaceShortcut(bar, notes, "old-notes"))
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
    fun urlStoreRoundTripsAndDropsWhatIsNoWebAddress() {
        val stored = ShortcutUrlStore.with(emptyMap(), notes.key, "https://notes.example.org/")
        val raw = ShortcutUrlStore.encode(stored + ("shortcut:x/y" to "javascript:alert(1)"))
        assertEquals(stored, ShortcutUrlStore.decode(raw))
        assertEquals(emptyMap(), ShortcutUrlStore.with(stored, notes.key, null))
        assertEquals(emptyMap(), ShortcutUrlStore.decode("not json"))
        assertEquals(emptyMap(), ShortcutUrlStore.decode(null))
    }

    @Test
    fun urlStoreKeepsTheNewest() {
        var urls = emptyMap<String, String>()
        for (i in 0..ShortcutUrlStore.MAX) urls = ShortcutUrlStore.with(urls, "k$i", "https://e$i.example/")
        assertEquals(ShortcutUrlStore.MAX, urls.size)
        assertTrue("k0" !in urls)
        assertTrue("k${ShortcutUrlStore.MAX}" in urls)
    }
}
