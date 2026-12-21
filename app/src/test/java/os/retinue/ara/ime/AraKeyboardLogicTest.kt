package os.retinue.ara.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class AraKeyboardLogicTest {

    @Test
    fun dictationAppendsAsIfTyped() {
        assertEquals("Hello", Draft().dictated("  Hello ").text)
        assertEquals("Hello world", Draft("Hello").dictated("world").text)
        assertEquals("Hello\nworld", Draft("Hello\n").dictated("world").text)
        assertEquals("Hello", Draft("Hello").dictated("   ").text)
    }

    @Test
    fun processReplacesAndCanBeUndone() {
        val processed = Draft("answer mara: yes").processed("Yes, Thursday works.")
        assertEquals("Yes, Thursday works.", processed.text)
        assertEquals("answer mara: yes", processed.undone().text)
        assertNull(processed.undone().undo)
    }

    @Test
    fun clearIsUndoableTypingInIsNot() {
        val cleared = Draft("draft").cleared()
        assertEquals("", cleared.text)
        assertEquals("draft", cleared.undone().text)
        assertEquals(Draft(), Draft("x").processed("y").typedIn())
        assertEquals(Draft(), Draft().cleared(), "clearing nothing leaves nothing to undo")
    }

    @Test
    fun pullingInKeepsTheEarlierDraft() {
        assertEquals(Draft("field", undo = "mine"), Draft("mine").pulledIn("field"))
        assertEquals(Draft("field", undo = null), Draft().pulledIn("field"))
    }

    @Test
    fun passwordAndNoLearningFieldsArePrivate() {
        val text = InputType.TYPE_CLASS_TEXT
        assertEquals(FieldKind.Normal, AraKeyboardLogic.fieldKind(text, 0))
        assertEquals(FieldKind.Normal, AraKeyboardLogic.fieldKind(text or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, 0))
        for (v in listOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )) {
            assertEquals(FieldKind.Private, AraKeyboardLogic.fieldKind(text or v, 0), "variation $v")
        }
        assertEquals(
            FieldKind.Private,
            AraKeyboardLogic.fieldKind(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD, 0),
        )
        assertEquals(FieldKind.Private, AraKeyboardLogic.fieldKind(text, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING))
        // A plain number field is not a PIN.
        assertEquals(FieldKind.Normal, AraKeyboardLogic.fieldKind(InputType.TYPE_CLASS_NUMBER, 0))
    }

    @Test
    fun urlsGoToTheEndpoint() {
        assertEquals("https://a.example/keyboard/process", AraKeyboardLogic.processUrl("https://a.example"))
        assertEquals("https://a.example/r/keyboard/process", AraKeyboardLogic.processUrl("https://a.example/r/"))
        assertEquals(
            "https://a.example/conversations/transcribe",
            AraKeyboardLogic.transcribeUrl("https://a.example"),
        )
    }

    @Test
    fun requestAndReply() {
        assertEquals("""{"text":"say \"hi\"\n"}""", AraKeyboardLogic.processBody("say \"hi\"\n"))
        assertEquals("Hi there", AraKeyboardLogic.replyText("""{"text":"Hi there","raw_text":"hi there","lang":"en"}"""))
        assertNull(AraKeyboardLogic.replyText("""{"error":"x"}"""))
        assertNull(AraKeyboardLogic.replyText("not json"))
    }

    @Test
    fun statusesMapToIssues() {
        assertEquals(KeyboardIssue.NotOffered, AraKeyboardLogic.issueFor(404))
        assertEquals(KeyboardIssue.SignIn, AraKeyboardLogic.issueFor(401))
        assertEquals(KeyboardIssue.SignIn, AraKeyboardLogic.issueFor(403))
        assertEquals(KeyboardIssue.TooLong, AraKeyboardLogic.issueFor(413))
        assertEquals(KeyboardIssue.Busy, AraKeyboardLogic.issueFor(429))
        assertEquals(KeyboardIssue.Unavailable, AraKeyboardLogic.issueFor(502))
        assertEquals(KeyboardIssue.Failed, AraKeyboardLogic.issueFor(400))
    }

    @Test
    fun onlyAFieldReadInFullIsPulledIn() {
        val max = AraKeyboardLogic.MAX_DRAFT
        assertEquals("ab", AraKeyboardLogic.wholeField("a", "b"))
        // Either side came back full: the field may hold more than was read.
        assertNull(AraKeyboardLogic.wholeField("x".repeat(max), ""))
        assertNull(AraKeyboardLogic.wholeField("", "x".repeat(max)))
        // Read in full, but longer than a draft may be.
        assertNull(AraKeyboardLogic.wholeField("x".repeat(max - 1), "yy"))
        assertEquals(max, AraKeyboardLogic.wholeField("x".repeat(max - 1), "y")!!.length)
    }

    @Test
    fun processSendsTheFieldAndReadsTheMode() {
        assertEquals(
            """{"text":"delete the last two words","field":"Hi there asdf","field_scope":"all"}""",
            AraKeyboardLogic.processBody("delete the last two words", FieldContext("Hi there asdf", 0, 13, false)),
        )
        assertEquals(
            """{"text":"x","field":"there","field_scope":"selection"}""",
            AraKeyboardLogic.processBody("x", FieldContext("there", 3, 8, true)),
        )
        assertTrue(AraKeyboardLogic.replyReplaces("""{"text":"Hi there","mode":"replace"}"""))
        assertFalse(AraKeyboardLogic.replyReplaces("""{"text":"Hi","mode":"insert"}"""))
        assertFalse(AraKeyboardLogic.replyReplaces("""{"text":"Hi"}"""), "an older server inserts")
        assertFalse(AraKeyboardLogic.replyReplaces("nope"))
    }

    @Test
    fun theFieldGoesAlongOnlyWhenReadInFull() {
        // The selection, with its place in the field.
        assertEquals(FieldContext("there", 13, 18, true), AraKeyboardLogic.fieldContext("Hi there", 3, 8, 10))
        // No selection: the whole field, cursor anywhere.
        assertEquals(FieldContext("Hi there", 0, 8, false), AraKeyboardLogic.fieldContext("Hi there", 2, 2, 0))
        // Not read from its start, empty, blank or nonsense: nothing.
        assertNull(AraKeyboardLogic.fieldContext("Hi there", 2, 2, 5))
        assertNull(AraKeyboardLogic.fieldContext("", 0, 0, 0))
        assertNull(AraKeyboardLogic.fieldContext("   ", 1, 1, 0))
        assertNull(AraKeyboardLogic.fieldContext("Hi", -1, -1, 0))
        // The editor does not know the text's place: not even the selection.
        assertNull(AraKeyboardLogic.fieldContext("Hi there", 3, 8, -1))
        // Came back full on a side: the field may hold more.
        val max = AraKeyboardLogic.MAX_DRAFT
        assertNull(AraKeyboardLogic.fieldContext("x".repeat(max), max, max, 0))
    }

    @Test
    fun theAraAppItselfGetsTheNarrowRow() {
        val text = InputType.TYPE_CLASS_TEXT
        assertEquals(FieldKind.Narrow, AraKeyboardLogic.fieldKind(text, 0, "os.retinue.ara", "os.retinue.ara"))
        assertEquals(FieldKind.Normal, AraKeyboardLogic.fieldKind(text, 0, "com.example.chat", "os.retinue.ara"))
        assertEquals(FieldKind.Normal, AraKeyboardLogic.fieldKind(text, 0, null, "os.retinue.ara"))
        // A password field stays private, even in the Ara app.
        assertEquals(
            FieldKind.Private,
            AraKeyboardLogic.fieldKind(text or InputType.TYPE_TEXT_VARIATION_PASSWORD, 0, "os.retinue.ara", "os.retinue.ara"),
        )
    }

    @Test
    fun processSaysWhereTheTextGoes() {
        val target = FieldTarget("com.example.calendar", "Calendar", "  Title\n", "text")
        assertEquals(
            """{"text":"x","target":{"package":"com.example.calendar","app":"Calendar","field_hint":"Title","field_kind":"text"}}""",
            AraKeyboardLogic.processBody("x", null, target),
        )
        // Only what is known goes along; long labels are cut.
        assertEquals(
            """{"text":"x","target":{"package":"p"}}""",
            AraKeyboardLogic.processBody("x", null, FieldTarget("p", null, " ", null)),
        )
        assertEquals(AraKeyboardLogic.MAX_TARGET, AraKeyboardLogic.clip("y".repeat(500))!!.length)
    }

    @Test
    fun inputTypesHaveAWord() {
        val text = InputType.TYPE_CLASS_TEXT
        assertEquals("text", AraKeyboardLogic.inputKind(text))
        assertEquals("multi-line text", AraKeyboardLogic.inputKind(text or InputType.TYPE_TEXT_FLAG_MULTI_LINE))
        assertEquals("e-mail subject", AraKeyboardLogic.inputKind(text or InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT))
        assertEquals("short message", AraKeyboardLogic.inputKind(text or InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE))
        assertEquals("search", AraKeyboardLogic.inputKind(text or InputType.TYPE_TEXT_VARIATION_FILTER))
        assertEquals("phone number", AraKeyboardLogic.inputKind(InputType.TYPE_CLASS_PHONE))
        assertNull(AraKeyboardLogic.inputKind(InputType.TYPE_NULL))
    }

    @Test
    fun pasteAppendsAndCanBeUndone() {
        val pasted = Draft("Hello ").pasted("world")
        assertEquals("Hello world", pasted.text)
        assertEquals("Hello ", pasted.undone().text)
        assertEquals(Draft("a"), Draft("a").pasted(""))
    }
}
