package os.retinue.ara.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import kotlin.test.assertEquals
import kotlin.test.assertNull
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
}
