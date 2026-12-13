package os.retinue.ara.ui

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Asks for the microphone on behalf of the Ara keyboard: an input method
 * cannot show the permission dialog itself. Invisible; it finishes as soon as
 * the user has answered, and the keyboard is back over the app's field.
 */
class MicPermissionActivity : ComponentActivity() {

    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) ask.launch(Manifest.permission.RECORD_AUDIO)
    }
}
