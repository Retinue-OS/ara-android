package os.retinue.ara.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The Ara keyboard's draft: what the user composes before anything reaches
 * the app's field. [undo] is the text a Process or a Clear replaced, so one
 * tap brings it back; typing the draft in leaves nothing to undo.
 */
data class Draft(val text: String = "", val undo: String? = null) {

    val isEmpty: Boolean get() = text.isBlank()

    /** Dictated words appended as if typed: one space between, none before the first. */
    fun dictated(words: String): Draft {
        val w = words.trim()
        if (w.isEmpty()) return this
        val joined = when {
            text.isEmpty() -> w
            text.last().isWhitespace() -> text + w
            else -> "$text $w"
        }
        return Draft(joined, undo)
    }

    /** Ara's reply replaces the draft; the draft it replaced can be had back. */
    fun processed(result: String): Draft = Draft(result, undo = text)

    /** The field's text loaded into the draft; the draft it replaced can be had back. */
    fun pulledIn(field: String): Draft = Draft(field, undo = text.takeIf { it.isNotEmpty() })

    /** Cleared by the user; undoable. */
    fun cleared(): Draft = if (text.isEmpty()) this else Draft("", undo = text)

    /** The draft went into the app's field: nothing is left, nothing to undo. */
    fun typedIn(): Draft = Draft()

    fun undone(): Draft = undo?.let { Draft(it) } ?: this
}

/** What the keyboard may do in the field it was opened for. */
enum class FieldKind {
    /** Draft, microphone, Process. */
    Normal,

    /**
     * A password field, or one whose app asks keyboards not to learn: no
     * draft and no Ara, nothing leaves the phone (issue #32, "Password fields").
     */
    Private,
}

/** Why a request to the instance did not give a text. */
enum class KeyboardIssue { NoEndpoint, NotOffered, SignIn, TooLong, FieldTooLong, Busy, Unavailable, Failed }

/** The pure rules of the Ara keyboard (the system input method, see AraInputMethodService). */
object AraKeyboardLogic {

    /** The server's limit for a draft (POST /keyboard/process). */
    const val MAX_DRAFT = 20000

    /** A take is stopped and transcribed after this long, as in the web app's dictation. */
    const val MAX_TAKE_MS = 3 * 60 * 1000

    private val json = Json { ignoreUnknownKeys = true }

    fun fieldKind(inputType: Int, imeOptions: Int): FieldKind {
        if (imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return FieldKind.Private
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val password = when (cls) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
        return if (password) FieldKind.Private else FieldKind.Normal
    }

    /**
     * The field's text to pull in, from what the app returned around the
     * cursor when asked for up to [MAX_DRAFT] characters on each side: null
     * when either side came back full, as the field may hold more than was
     * read, and selecting and replacing "all of it" would then overwrite text
     * the draft never had.
     */
    fun wholeField(before: String, after: String): String? {
        if (before.length >= MAX_DRAFT || after.length >= MAX_DRAFT) return null
        if (before.length + after.length > MAX_DRAFT) return null
        return before + after
    }

    /** Where Process sends the draft, on the instance at [base] (a normalized base URL). */
    fun processUrl(base: String): String = "${base.trimEnd('/')}/keyboard/process"

    /**
     * Where a take is transcribed: the web app's own dictation path, Whisper
     * and then the instance's cleanup pass (names, punctuation), so a take
     * typed in without Process reads as well as one dictated in the dashboard.
     */
    fun transcribeUrl(base: String): String = "${base.trimEnd('/')}/conversations/transcribe"

    fun processBody(draft: String): String =
        JsonObject(mapOf("text" to JsonPrimitive(draft))).toString()

    /** The `text` of a JSON reply ({"text": …}); null when there is none. */
    fun replyText(body: String): String? = runCatching {
        json.parseToJsonElement(body).jsonObject["text"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    /** What an unsuccessful HTTP status means for the user. */
    fun issueFor(status: Int): KeyboardIssue = when (status) {
        404, 405 -> KeyboardIssue.NotOffered
        401, 403 -> KeyboardIssue.SignIn
        413 -> KeyboardIssue.TooLong
        429 -> KeyboardIssue.Busy
        502, 503, 504 -> KeyboardIssue.Unavailable
        else -> KeyboardIssue.Failed
    }
}
