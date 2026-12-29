package os.retinue.ara.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import os.retinue.ara.web.ShellWebView

/**
 * The Ara keyboard's draft: what the user composes before anything reaches
 * the app's field. [undo] is the text a Process or a Clear replaced, so one
 * tap brings it back; typing the draft in leaves nothing to undo.
 *
 * [replaces] is the field's text this draft is to replace (Ara edited it):
 * Type it in replaces that text rather than inserting at the cursor. It
 * belongs to the text, so [undo] comes back with its own, [undoReplaces].
 */
data class Draft(
    val text: String = "",
    val undo: String? = null,
    val replaces: FieldContext? = null,
    val undoReplaces: FieldContext? = null,
) {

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
        return edited(joined)
    }

    /** The user changed the text; what it replaces and what undo brings back stay. */
    fun edited(text: String): Draft = copy(text = text)

    /**
     * Ara's reply replaces the draft; the draft it replaced can be had back.
     * [replaces]: the field's text the reply is an edit of, if it is one.
     */
    fun processed(result: String, replaces: FieldContext? = null): Draft =
        Draft(result, undo = text, replaces = replaces, undoReplaces = this.replaces)

    /** The clipboard's text appended as it is (no space added: it may be part of a word). */
    fun pasted(clip: String): Draft =
        if (clip.isEmpty()) this else Draft(text + clip, undo = text, replaces = replaces, undoReplaces = replaces)

    /** The field's text loaded into the draft; the draft it replaced can be had back. */
    fun pulledIn(field: String): Draft =
        if (text.isEmpty()) Draft(field) else Draft(field, undo = text, undoReplaces = replaces)

    /** Cleared by the user; undoable. */
    fun cleared(): Draft =
        if (text.isEmpty()) copy(replaces = null) else Draft("", undo = text, undoReplaces = replaces)

    /** The draft went into the app's field: nothing is left, nothing to undo. */
    fun typedIn(): Draft = Draft()

    fun undone(): Draft = undo?.let { Draft(it, replaces = undoReplaces) } ?: this
}

/**
 * The text of the app's field that goes along with a Process, so the draft can
 * be an instruction about it: [text] spans [start]..[end] of the field, either
 * the user's selection there or the whole field ([selection] false).
 */
data class FieldContext(val text: String, val start: Int, val end: Int, val selection: Boolean)

/**
 * Where the text goes, as Android tells the keyboard (EditorInfo): sent with a
 * Process so Ara writes for that place — a calendar title, a chat message, a
 * search. [app] is the label the phone shows for [pkg]; [hint] the field's
 * label or placeholder; [kind] a word for the field's input type.
 */
data class FieldTarget(val pkg: String, val app: String?, val hint: String?, val kind: String?)

/** What the keyboard may do in the field it was opened for. */
enum class FieldKind {
    /** Draft, microphone, Process. */
    Normal,

    /**
     * A field of the Ara app itself, whose web app has its own dictation and
     * Ara: the draft, microphone and Process would be redundant, so only a
     * narrow row — paste, ⌫, ↵ and the switch key.
     */
    Narrow,

    /**
     * A password field, or one whose app asks keyboards not to learn: no
     * draft and no Ara, nothing leaves the phone (issue #32, "Password fields").
     */
    Private,
}

/** Why a request to the instance did not give a text. */
enum class KeyboardIssue { NoEndpoint, NotOffered, SignIn, TooLong, FieldTooLong, FieldUnreadable, Busy, Unavailable, Failed, ClipboardEmpty, PasteTooLong }

/** The pure rules of the Ara keyboard (the system input method, see AraInputMethodService). */
object AraKeyboardLogic {

    /** The server's limit for a draft (POST /keyboard/process). */
    const val MAX_DRAFT = 20000

    /** A take is stopped and transcribed after this long, as in the web app's dictation. */
    const val MAX_TAKE_MS = 3 * 60 * 1000

    private val json = Json { ignoreUnknownKeys = true }

    /** The marker the Ara app's dashboard WebView puts on its fields (ShellWebView.DASHBOARD_FIELD). */
    const val DASHBOARD_FIELD = ShellWebView.DASHBOARD_FIELD

    /**
     * What the keyboard may do in a field: Private wins (a password field in
     * the dashboard stays private); then a dashboard field — of the Ara app
     * itself ([ownPackage]) and marked [DASHBOARD_FIELD] in its
     * [privateImeOptions] — is Narrow. The app's other fields (the launcher's
     * search, a folder's name) have no microphone of their own and keep the
     * full keyboard; another app's marker counts for nothing.
     */
    fun fieldKind(
        inputType: Int,
        imeOptions: Int,
        pkg: String? = null,
        ownPackage: String? = null,
        privateImeOptions: String? = null,
    ): FieldKind {
        val kind = privacy(inputType, imeOptions)
        if (kind == FieldKind.Private) return kind
        val marked = privateImeOptions?.split(',')?.any { it.trim() == DASHBOARD_FIELD } == true
        return if (pkg != null && pkg == ownPackage && marked) FieldKind.Narrow else kind
    }

    private fun privacy(inputType: Int, imeOptions: Int): FieldKind {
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

    /** At most this many characters of each [FieldTarget] member are sent. */
    const val MAX_TARGET = 200

    /** A word for a field's input type, for the model: what kind of text belongs there. */
    fun inputKind(inputType: Int, imeOptions: Int = 0): String? {
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        // Search boxes usually say so in imeOptions, not in inputType:
        // Android's SearchView and Chromium's <input type="search"> are plain
        // text with IME_ACTION_SEARCH.
        if (cls == InputType.TYPE_CLASS_TEXT &&
            imeOptions and EditorInfo.IME_MASK_ACTION == EditorInfo.IME_ACTION_SEARCH
        ) return "search"
        return when (cls) {
            InputType.TYPE_CLASS_NUMBER -> "number"
            InputType.TYPE_CLASS_PHONE -> "phone number"
            InputType.TYPE_CLASS_DATETIME -> "date or time"
            InputType.TYPE_CLASS_TEXT -> when (variation) {
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> "e-mail address"
                InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT -> "e-mail subject"
                InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE -> "short message"
                InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE -> "message"
                InputType.TYPE_TEXT_VARIATION_PERSON_NAME -> "person's name"
                InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS -> "postal address"
                InputType.TYPE_TEXT_VARIATION_URI -> "web address"
                InputType.TYPE_TEXT_VARIATION_FILTER -> "search"
                else -> if (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0) "multi-line text" else "text"
            }
            else -> null
        }
    }

    /** A short single-line value, or null for nothing worth sending. */
    fun clip(value: CharSequence?): String? =
        value?.toString()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }?.joinToString(" ")
            ?.take(MAX_TARGET)?.takeIf { it.isNotEmpty() }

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

    fun processBody(draft: String, field: FieldContext? = null, target: FieldTarget? = null): String {
        val body = mutableMapOf<String, JsonElement>("text" to JsonPrimitive(draft))
        if (field != null) {
            body["field"] = JsonPrimitive(field.text)
            body["field_scope"] = JsonPrimitive(if (field.selection) "selection" else "all")
        }
        if (target != null) {
            val t = mutableMapOf<String, JsonElement>("package" to JsonPrimitive(target.pkg.take(MAX_TARGET)))
            clip(target.app)?.let { t["app"] = JsonPrimitive(it) }
            clip(target.hint)?.let { t["field_hint"] = JsonPrimitive(it) }
            target.kind?.let { t["field_kind"] = JsonPrimitive(it) }
            body["target"] = JsonObject(t)
        }
        return JsonObject(body).toString()
    }

    /**
     * What goes along with a Process, from the app's text around the cursor
     * (InputConnection.getSurroundingText asked for [MAX_DRAFT] on each side):
     * the selection when there is one, else the whole field — but only a
     * field read in full ([offset] 0, and [wholeField]), since a "replace"
     * would otherwise overwrite text the model never saw. Null for nothing
     * to send.
     */
    fun fieldContext(text: String, selStart: Int, selEnd: Int, offset: Int): FieldContext? {
        // offset -1: the editor does not know where this text sits, so a
        // replace could not find it again.
        if (offset < 0 || selStart < 0 || selEnd < selStart || selEnd > text.length) return null
        if (selEnd > selStart) {
            val sel = text.substring(selStart, selEnd)
            if (sel.isBlank() || sel.length > MAX_DRAFT) return null
            return FieldContext(sel, offset + selStart, offset + selEnd, selection = true)
        }
        if (offset != 0) return null
        val whole = wholeField(text.substring(0, selStart), text.substring(selEnd)) ?: return null
        if (whole.isBlank()) return null
        return FieldContext(whole, 0, whole.length, selection = false)
    }

    /**
     * The fallback for an editor that cannot say where its text sits
     * (getSurroundingText null, or offset -1 — web views' fields often):
     * the field from what it returned before the cursor, selected, and after
     * it, each asked for up to [MAX_DRAFT]. The places are absolute only if
     * [before] reaches back to the field's start: it must be as long as the
     * selection's start the editor reports ([selStart], -1 for unknown) —
     * an editor may return only the current paragraph, and a replace would
     * then overwrite the wrong text. [selected] must be as long as the
     * reported selection too (up to [selEnd]): getSelectedText returns null
     * when it fails, and the selected text would be missing from the middle.
     * Null when either does not hold, when either side came back full (the
     * field may hold more than was read), or for nothing to send.
     */
    fun fieldFromParts(before: String, selected: String, after: String, selStart: Int, selEnd: Int): FieldContext? {
        if (!readFromStart(before, selected, after, selStart, selEnd)) return null
        if (selected.isNotEmpty()) {
            if (selected.isBlank() || selected.length > MAX_DRAFT) return null
            return FieldContext(selected, before.length, before.length + selected.length, selection = true)
        }
        val whole = wholeField(before, after) ?: return null
        if (whole.isBlank()) return null
        return FieldContext(whole, 0, whole.length, selection = false)
    }

    /**
     * Whether [target] is still where it was sent from, read the
     * [fieldFromParts] way: the field read in full holds its text at its
     * place — and, for the whole field, nothing else.
     */
    fun stillThereInParts(
        before: String, selected: String, after: String, selStart: Int, selEnd: Int, target: FieldContext,
    ): Boolean {
        if (!readFromStart(before, selected, after, selStart, selEnd)) return false
        val full = before + selected + after
        if (target.start < 0 || target.end > full.length || target.start > target.end) return false
        if (full.substring(target.start, target.end) != target.text) return false
        return target.selection || full.length == target.text.length
    }

    /** A parts read that is whole and placed: from the field's start to its end. */
    private fun readFromStart(before: String, selected: String, after: String, selStart: Int, selEnd: Int): Boolean =
        selStart >= 0 && before.length == selStart && selected.length == selEnd - selStart &&
            before.length < MAX_DRAFT && after.length < MAX_DRAFT

    /** Whether a Process reply asks for the field's text to be replaced ({"mode": "replace"}). */
    fun replyReplaces(body: String): Boolean = runCatching {
        json.parseToJsonElement(body).jsonObject["mode"]?.jsonPrimitive?.contentOrNull == "replace"
    }.getOrDefault(false)

    /** The `text` of a JSON reply ({"text": …}); null when there is none. */
    fun replyText(body: String): String? = runCatching {
        json.parseToJsonElement(body).jsonObject["text"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    /** What an unsuccessful HTTP status means for the user. */
    fun issueFor(status: Int): KeyboardIssue = when (status) {
        404, 405 -> KeyboardIssue.NotOffered
        401, 403 -> KeyboardIssue.SignIn
        413 -> KeyboardIssue.TooLong
        // The draft only edits the field's text, which the keyboard could not send.
        422 -> KeyboardIssue.FieldUnreadable
        429 -> KeyboardIssue.Busy
        502, 503, 504 -> KeyboardIssue.Unavailable
        else -> KeyboardIssue.Failed
    }
}
