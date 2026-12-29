package os.retinue.ara.web

import android.content.Context
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.WebView
import os.retinue.ara.shell.ShellDecisions

/**
 * The shell's WebView: the soft keyboard stays up while one of its own popups
 * (the language list, the input-method picker) has the window focus. See
 * [ShellDecisions.passWindowFocusChange] for the Chromium bug this works around.
 *
 * With [dashboardFields] its fields carry [DASHBOARD_FIELD] in their
 * `privateImeOptions`, so the Ara keyboard knows the dashboard — with its own
 * microphone and Ara — is the field's owner and shows only its narrow row.
 * Other fields of the app (the launcher's search, a folder's name, the local
 * settings page) keep the full keyboard.
 */
class ShellWebView(context: Context, private val dashboardFields: Boolean = false) : WebView(context) {

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val ic = super.onCreateInputConnection(outAttrs)
        if (dashboardFields) {
            outAttrs.privateImeOptions = listOfNotNull(outAttrs.privateImeOptions?.takeIf { it.isNotEmpty() }, DASHBOARD_FIELD)
                .joinToString(",")
        }
        return ic
    }

    companion object {
        /** The marker on a dashboard field (EditorInfo.privateImeOptions). */
        const val DASHBOARD_FIELD = "os.retinue.ara.dashboardField"
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        val keyboardUp = rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
        if (ShellDecisions.passWindowFocusChange(hasWindowFocus, keyboardUp)) {
            super.onWindowFocusChanged(hasWindowFocus)
        }
    }
}
