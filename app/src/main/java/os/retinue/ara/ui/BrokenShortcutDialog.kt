package os.retinue.ara.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import os.retinue.ara.R
import os.retinue.ara.launcher.LauncherEntry
import os.retinue.ara.launcher.ShortcutUrls

/**
 * The keys of the web apps whose shortcut the browser removed or disabled
 * (see ShellViewModel.brokenShortcuts): their icons carry a badge.
 */
val LocalBrokenShortcuts = compositionLocalOf<Set<String>> { emptySet() }

/**
 * A web app whose shortcut is gone (the browser removed or disabled it):
 * reinstall it in that browser, open its address without, or remove it. Its
 * address is never asked for when installing; it can be added here, for an
 * entry pinned before Ara kept addresses or whose browser put none where a
 * launcher can see it.
 */
@Composable
fun BrokenShortcutDialog(
    entry: LauncherEntry.Shortcut,
    url: String?,
    onReinstall: () -> Unit,
    onOpen: (String) -> Unit,
    onSaveUrl: (String) -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    var editingUrl by remember { mutableStateOf(false) }
    var draft by remember(url) { mutableStateOf(url.orEmpty()) }
    val normalized = ShortcutUrls.normalize(draft)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.broken_shortcut_title, entry.label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.broken_shortcut_body), style = MaterialTheme.typography.bodyMedium)
                if (editingUrl) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        label = { Text(stringResource(R.string.broken_shortcut_url_label)) },
                        singleLine = true,
                        isError = draft.isNotBlank() && normalized == null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        enabled = normalized != null,
                        onClick = {
                            normalized?.let(onSaveUrl)
                            editingUrl = false
                        },
                    ) { Text(stringResource(R.string.broken_shortcut_url_save)) }
                } else if (url != null) {
                    Text(url, style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { onOpen(url) }) { Text(stringResource(R.string.broken_shortcut_open)) }
                    TextButton(onClick = { editingUrl = true }) { Text(stringResource(R.string.broken_shortcut_url_edit)) }
                } else {
                    TextButton(onClick = { editingUrl = true }) { Text(stringResource(R.string.broken_shortcut_url_add)) }
                }
                TextButton(onClick = onRemove) { Text(stringResource(R.string.broken_shortcut_remove)) }
            }
        },
        confirmButton = { TextButton(onClick = onReinstall) { Text(stringResource(R.string.broken_shortcut_reinstall)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
