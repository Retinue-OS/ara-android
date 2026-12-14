package os.retinue.ara.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Asks for the microphone on behalf of the Ara keyboard: an input method
 * cannot show the permission dialog itself. Invisible; it finishes as soon as
 * the user has answered, and the keyboard is back over the app's field. Where
 * Android no longer shows the dialog (refused twice), Ara's page in Android's
 * app settings opens instead: only there can the microphone be allowed now.
 */
class MicPermissionActivity : ComponentActivity() {

    private var mayHaveStoppedAsking = false

    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // No rationale before and none after a refusal: Android answered without asking.
        if (!granted && mayHaveStoppedAsking &&
            !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
        ) {
            openAppSettings(this)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            mayHaveStoppedAsking = !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            ask.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    companion object {
        /** Ara's page in Android's app settings, where its permissions are given. */
        fun openAppSettings(activity: ComponentActivity) {
            runCatching {
                activity.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)),
                )
            }
        }
    }
}
