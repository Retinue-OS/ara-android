package os.retinue.ara.ime

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat

/**
 * Where the Ara keyboard stands on this phone, for the settings card: switched
 * on in Android's keyboard list, the keyboard in use now, and whether its
 * microphone may record. Android lets no app switch a keyboard on itself; the
 * card links to the system's list and its keyboard picker instead.
 */
data class AraKeyboardSetupState(
    val enabled: Boolean = false,
    val selected: Boolean = false,
    val micGranted: Boolean = false,
)

object AraKeyboardSetup {

    fun state(context: Context): AraKeyboardSetupState {
        val imm = context.getSystemService(InputMethodManager::class.java)
        val ours = ComponentName(context, AraInputMethodService::class.java)
        val id = imm?.enabledInputMethodList?.firstOrNull { it.component == ours }?.id
        val current = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        return AraKeyboardSetupState(
            enabled = id != null,
            selected = id != null && id == current,
            micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    /** Android's list of on-screen keyboards, where the Ara keyboard is switched on. */
    fun enableSettings(): Intent = Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)

    /** Android's keyboard picker: works only while an app of the user's has the focus. */
    fun showPicker(context: Context) {
        context.getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
    }
}
