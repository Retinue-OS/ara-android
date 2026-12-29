package os.retinue.ara.ime

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import os.retinue.ara.ui.AraTheme
import os.retinue.ara.ui.MicPermissionActivity

/** What the keyboard is busy with, if anything. */
enum class KeyboardPhase { Idle, Recording, Transcribing, Processing }

/** The whole state the keyboard's view shows. */
data class KeyboardUiState(
    val draft: Draft = Draft(),
    val phase: KeyboardPhase = KeyboardPhase.Idle,
    val field: FieldKind = FieldKind.Normal,
    val issue: KeyboardIssue? = null,
    val micDenied: Boolean = false,
    /** The system wants the keyboard to offer its own switch key (issue #32). */
    val showSwitchKey: Boolean = false,
    /**
     * The field's text a Process edited (the draft was an instruction about
     * it): Type it in replaces that text rather than inserting at the cursor.
     */
    val replaces: FieldContext? = null,
    /** Where the text goes (the app and field), sent with a Process. */
    val target: FieldTarget? = null,
)

/**
 * Ara as the phone's system keyboard (issue #32, step 1: the shell). The
 * keyboard does not type into the app directly: text is composed in its own
 * draft — dictated, or pulled in from the field — and reworked by Ara on
 * *Process*; *Type it in* enters it into the app's field and clears the
 * draft. Sending stays the user's own tap in the app.
 *
 * Process sends the field's text along (the selection there, else the whole
 * field), so the draft can be an instruction about it ("delete the last two
 * words", "fix the typos"); when Ara says it edited that text, Type it in
 * replaces it instead of inserting at the cursor.
 *
 * Nothing reaches the app's field before Type it in. A dictation take goes to
 * the foreground instance's `/conversations/transcribe` when the user stops
 * recording (its Whisper and cleanup pass, as for the web app's dictation);
 * the draft goes to the instance only on Process. In a password field, or where
 * the app asks keyboards not to learn, there is no draft and no Ara: the
 * view says so and offers only the switch to another keyboard.
 *
 * In the Ara app's own fields the dashboard has its own dictation and Ara, so
 * the keyboard is a narrow row: paste, ⌫, ↵ and the switch key. Elsewhere,
 * Process tells Ara which app and field the text goes into (EditorInfo's
 * package, the app's label, the field's hint and input type).
 */
class AraInputMethodService : InputMethodService(), LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    private val vmStore = ViewModelStore()
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val viewModelStore: ViewModelStore get() = vmStore
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null
    /**
     * Which request may still change the keyboard's state: Cancel, and each
     * new request, move it on, so an answer that arrives later for an older
     * one (a cancelled Process the network still finished) is dropped.
     */
    private var generation = 0
    private lateinit var client: AraKeyboardClient
    private lateinit var recorder: DraftRecorder

    private var state by mutableStateOf(KeyboardUiState())

    /**
     * The selection's start and end in the field, as the editor reports them
     * (EditorInfo, then onUpdateSelection); -1 when unknown. A field read in
     * parts is placed only when the text before the cursor and the selected
     * text are as long as these say.
     */
    private var selStart = -1
    private var selEnd = -1

    override fun onCreate() {
        super.onCreate()
        savedState.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        client = AraKeyboardClient(this)
        recorder = DraftRecorder(this)
    }

    override fun onCreateInputView(): View {
        // Compose finds its owners on the window's decor view.
        window.window?.decorView?.let { decor ->
            decor.setViewTreeLifecycleOwner(this)
            decor.setViewTreeViewModelStoreOwner(this)
            decor.setViewTreeSavedStateRegistryOwner(this)
        }
        return ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@AraInputMethodService)
            setViewTreeViewModelStoreOwner(this@AraInputMethodService)
            setViewTreeSavedStateRegistryOwner(this@AraInputMethodService)
            setContent {
                AraTheme {
                    AraKeyboardView(
                        state = state,
                        actions = actions,
                    )
                }
            }
        }
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        selStart = attribute?.initialSelStart ?: -1
        selEnd = attribute?.initialSelEnd ?: -1
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        selStart = minOf(newSelStart, newSelEnd)
        selEnd = maxOf(newSelStart, newSelEnd)
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        val pkg = info.packageName
        val kind = AraKeyboardLogic.fieldKind(info.inputType, info.imeOptions, pkg, packageName, info.privateImeOptions)
        state = state.copy(
            field = kind,
            // Only a field Process works in learns where its text goes.
            target = if (kind == FieldKind.Normal) pkg?.let { target(info, it) } else null,
            issue = null,
            micDenied = false,
            showSwitchKey = shouldOfferSwitchingToNextInputMethod(),
        )
    }

    /** The app and field Android says this input is for (EditorInfo). */
    private fun target(info: EditorInfo, pkg: String): FieldTarget {
        // The label the phone shows for the app. Android lets the current
        // input method see the app it is typing into; a lookup that fails
        // anyway leaves only the package name.
        val app = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0))
        }.getOrNull()
        return FieldTarget(
            pkg = pkg,
            app = AraKeyboardLogic.clip(app),
            hint = AraKeyboardLogic.clip(info.hintText ?: info.label),
            kind = AraKeyboardLogic.inputKind(info.inputType, info.imeOptions),
        )
    }

    /** The clipboard's text, or null for none (or one the phone keeps from the keyboard). */
    private fun clipboardText(): String? {
        val cm = getSystemService(CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return null
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return null
        if (clip.itemCount == 0) return null
        val item = clip.getItemAt(0)
        // Text only: coercing a URI clip would read its whole content stream
        // on the main thread.
        return (item.text ?: item.htmlText?.let { android.text.Html.fromHtml(it, 0) })
            ?.toString()?.takeIf { it.isNotEmpty() }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        // A take is not left running behind a hidden keyboard.
        if (state.phase == KeyboardPhase.Recording) {
            recorder.discard()
            state = state.copy(phase = KeyboardPhase.Idle)
        }
        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        super.onFinishInputView(finishingInput)
    }

    override fun onDestroy() {
        recorder.discard()
        scope.cancel()
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        vmStore.clear()
        super.onDestroy()
    }

    // The draft is the keyboard's own field; full-screen extract mode would hide it.
    override fun onEvaluateFullscreenMode(): Boolean = false

    private val actions = object : KeyboardActions {
        override fun edit(text: String) {
            state = state.copy(draft = Draft(text, state.draft.undo), issue = null)
        }

        override fun mic() = toggleMic()

        override fun process() = runProcess()

        override fun typeIn() {
            val text = state.draft.text
            if (text.isEmpty()) return
            val ic = currentInputConnection ?: return
            // The text a Process edited is selected first, so the result
            // replaces it — only while it is still there as it was sent;
            // otherwise the result is inserted at the cursor, overwriting nothing.
            state.replaces?.let { target -> if (stillThere(ic, target)) ic.setSelection(target.start, target.end) }
            ic.commitText(text, 1)
            state = state.copy(draft = state.draft.typedIn(), issue = null, replaces = null)
        }

        override fun pullIn() {
            val ic = currentInputConnection ?: return
            val selected = ic.getSelectedText(0)?.toString()
            val text = if (!selected.isNullOrEmpty()) {
                if (selected.length > AraKeyboardLogic.MAX_DRAFT) {
                    state = state.copy(issue = KeyboardIssue.FieldTooLong)
                    return
                }
                selected
            } else {
                // The whole field: everything before and after the cursor.
                val before = ic.getTextBeforeCursor(AraKeyboardLogic.MAX_DRAFT, 0)?.toString().orEmpty()
                val after = ic.getTextAfterCursor(AraKeyboardLogic.MAX_DRAFT, 0)?.toString().orEmpty()
                if (before.isEmpty() && after.isEmpty()) return
                // Only a field read in full is selected and later replaced.
                val whole = AraKeyboardLogic.wholeField(before, after) ?: run {
                    state = state.copy(issue = KeyboardIssue.FieldTooLong)
                    return
                }
                // Select it, so "Type it in" replaces what was pulled in.
                ic.setSelection(0, whole.length)
                whole
            }
            state = state.copy(draft = state.draft.pulledIn(text), issue = null, replaces = null)
        }

        // Paste: into the draft where there is one (to be processed or typed
        // in like any other draft text), else straight into the app's field.
        override fun paste() {
            val text = clipboardText() ?: run {
                state = state.copy(issue = KeyboardIssue.ClipboardEmpty)
                return
            }
            when (state.field) {
                FieldKind.Normal -> {
                    if (state.phase != KeyboardPhase.Idle) return
                    if (state.draft.text.length + text.length > AraKeyboardLogic.MAX_DRAFT) {
                        state = state.copy(issue = KeyboardIssue.PasteTooLong)
                        return
                    }
                    state = state.copy(draft = state.draft.pasted(text), issue = null)
                }
                FieldKind.Narrow -> {
                    currentInputConnection?.commitText(text, 1)
                    state = state.copy(issue = null)
                }
                // No paste of the keyboard's into a password field.
                FieldKind.Private -> Unit
            }
        }

        override fun clear() {
            state = state.copy(draft = state.draft.cleared(), issue = null, replaces = null)
        }

        override fun undo() {
            state = state.copy(draft = state.draft.undone(), issue = null, replaces = null)
        }

        override fun enter() {
            val ic = currentInputConnection ?: return
            val info = currentInputEditorInfo
            val action = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
            if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED &&
                info?.imeOptions?.and(EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0
            ) {
                ic.performEditorAction(action)
            } else {
                ic.commitText("\n", 1)
            }
        }

        // A Delete key press, sent at once: the app deletes the selection,
        // or the character (grapheme) before the cursor, itself — EditText,
        // WebView and terminals alike. Asking the field first
        // (getSelectedText, getTextBeforeCursor) blocks for up to ~2 s in
        // apps that answer slowly or not at all, and the deletion then lands
        // wherever the cursor has moved meanwhile.
        override fun backspace() {
            currentInputConnection ?: return
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        }

        override fun switchKeyboard() {
            if (!switchToNextInputMethod(false)) {
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .showInputMethodPicker()
            }
        }

        override fun cancel() {
            generation++
            work?.cancel()
            if (state.phase == KeyboardPhase.Recording) recorder.discard()
            state = state.copy(phase = KeyboardPhase.Idle)
        }
    }

    private fun toggleMic() {
        when (state.phase) {
            KeyboardPhase.Recording -> finishTake()
            KeyboardPhase.Idle -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    // An input method cannot ask itself: a small activity of the app does.
                    state = state.copy(micDenied = true)
                    startActivity(
                        Intent(this, MicPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    return
                }
                val started = recorder.start(onMaxDuration = { finishTake() })
                state = if (started) {
                    state.copy(phase = KeyboardPhase.Recording, issue = null, micDenied = false)
                } else {
                    state.copy(issue = KeyboardIssue.Failed)
                }
            }
            else -> Unit
        }
    }

    private fun finishTake() {
        if (state.phase != KeyboardPhase.Recording) return
        val take = recorder.stop()
        if (take == null) {
            state = state.copy(phase = KeyboardPhase.Idle)
            return
        }
        state = state.copy(phase = KeyboardPhase.Transcribing)
        val mine = ++generation
        work = scope.launch {
            try {
                val r = client.transcribe(take, DraftRecorder.MIME)
                if (mine == generation) {
                    state = when (r) {
                        is KeyboardResult.Text -> state.copy(draft = state.draft.dictated(r.text))
                        is KeyboardResult.Issue -> state.copy(issue = r.issue)
                    }
                }
            } finally {
                take.delete()
                if (mine == generation) state = state.copy(phase = KeyboardPhase.Idle)
            }
        }
    }

    /**
     * The field's text to send with a Process: the selection, else the whole
     * field read in full. An editor that cannot place its text
     * (getSurroundingText null or offset -1, as web views' fields often) is
     * read the way Pull in reads it, before, selected and after the cursor —
     * or Process would go without the field, and an instruction about it
     * ("delete all but the last sentence") would come back as the text.
     */
    private fun fieldContext(ic: InputConnection?): FieldContext? {
        ic ?: return null
        val around = ic.getSurroundingText(AraKeyboardLogic.MAX_DRAFT, AraKeyboardLogic.MAX_DRAFT, 0)
        if (around != null && around.offset >= 0) {
            return AraKeyboardLogic.fieldContext(
                around.text.toString(), around.selectionStart, around.selectionEnd, around.offset,
            )
        }
        val (before, selected, after) = parts(ic)
        return AraKeyboardLogic.fieldFromParts(before, selected, after, selStart, selEnd)
    }

    /** The field's text before, selected and after the cursor, each up to MAX_DRAFT. */
    private fun parts(ic: InputConnection): Triple<String, String, String> = Triple(
        ic.getTextBeforeCursor(AraKeyboardLogic.MAX_DRAFT, 0)?.toString().orEmpty(),
        ic.getSelectedText(0)?.toString().orEmpty(),
        ic.getTextAfterCursor(AraKeyboardLogic.MAX_DRAFT, 0)?.toString().orEmpty(),
    )

    /** Whether the field still holds [target]'s text where it was sent from. */
    private fun stillThere(ic: InputConnection, target: FieldContext): Boolean {
        val now = if (target.selection) fieldContext(ic)?.takeIf { it.selection } else fieldContext(ic)
        if (now != null && now.start == target.start && now.text == target.text) return true
        // The selection may have collapsed since (the cursor moved): read the span itself.
        val around = ic.getSurroundingText(AraKeyboardLogic.MAX_DRAFT, AraKeyboardLogic.MAX_DRAFT, 0)
        if (around == null || around.offset < 0) {
            val (before, selected, after) = parts(ic)
            return AraKeyboardLogic.stillThereInParts(before, selected, after, selStart, selEnd, target)
        }
        val from = target.start - around.offset
        val to = target.end - around.offset
        val text = around.text.toString()
        return from >= 0 && to <= text.length && text.substring(from, to) == target.text &&
            (target.selection || text.length == target.text.length && around.offset == 0)
    }

    private fun runProcess() {
        val draft = state.draft.text.trim()
        if (draft.isEmpty() || state.phase != KeyboardPhase.Idle) return
        // Only a Normal field is worked on by Ara; nothing leaves the phone from the others.
        if (state.field != FieldKind.Normal) return
        if (draft.length > AraKeyboardLogic.MAX_DRAFT) {
            state = state.copy(issue = KeyboardIssue.TooLong)
            return
        }
        // Read before the request: the field as the user sees it now.
        // Never from a private field (the view offers no Process there anyway).
        val field = if (state.field == FieldKind.Normal) fieldContext(currentInputConnection) else null
        state = state.copy(phase = KeyboardPhase.Processing, issue = null)
        val mine = ++generation
        work = scope.launch {
            try {
                val r = client.process(draft, field, state.target)
                if (mine == generation) {
                    state = when (r) {
                        is KeyboardResult.Text -> state.copy(
                            draft = state.draft.processed(r.text),
                            replaces = if (r.replaces) field else null,
                        )
                        is KeyboardResult.Issue -> state.copy(issue = r.issue)
                    }
                }
            } finally {
                if (mine == generation) state = state.copy(phase = KeyboardPhase.Idle)
            }
        }
    }
}

/** What the keyboard's view can ask of the service. */
interface KeyboardActions {
    fun edit(text: String)
    fun mic()
    fun process()
    fun typeIn()
    fun pullIn()
    fun paste()
    fun clear()
    fun undo()
    fun enter()
    fun backspace()
    fun switchKeyboard()
    fun cancel()
}
