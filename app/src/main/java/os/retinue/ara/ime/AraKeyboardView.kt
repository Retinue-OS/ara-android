package os.retinue.ara.ime

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import os.retinue.ara.R

/**
 * The keyboard's view (issue #32): the draft area taking most of the space,
 * the input buttons on its right (the microphone, pull in, paste; Dasher and
 * the conventional keyboard come in later steps), and Process and Type it in
 * below it. In a private field only a notice and the switch key; in the Ara
 * app's own fields a narrow row (switch, paste, ⌫, ↵).
 */
@Composable
fun AraKeyboardView(state: KeyboardUiState, actions: KeyboardActions) {
    // A Surface, not a bare background: it also sets the content colour
    // (onSurface) the icon buttons and texts take. Without it they fell back
    // to black and vanished on the dark theme's surface.
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(8.dp),
        ) {
            when (state.field) {
                FieldKind.Private -> PrivateField(state, actions)
                FieldKind.Narrow -> NarrowRow(state, actions)
                FieldKind.Normal -> DraftArea(state, actions)
            }
        }
    }
}

@Composable
private fun PrivateField(state: KeyboardUiState, actions: KeyboardActions) {
    Row(
        Modifier.fillMaxWidth().height(120.dp).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Filled.Lock, contentDescription = null)
        Text(
            stringResource(R.string.ime_private_field),
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
        )
        FilledTonalButton(onClick = actions::switchKeyboard) {
            Icon(Icons.Filled.Keyboard, contentDescription = null)
            Text(stringResource(R.string.ime_switch_keyboard), Modifier.padding(start = 8.dp))
        }
    }
}

/**
 * In the Ara app's own fields: one row of keys acting on the field — the
 * dashboard there has its own dictation and Ara, so no draft and no Process.
 */
@Composable
private fun NarrowRow(state: KeyboardUiState, actions: KeyboardActions) {
    // A Process or take started in another app still shows, with its Cancel.
    if (state.issue != null || state.phase != KeyboardPhase.Idle) StatusLine(state, actions)
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        if (state.showSwitchKey) {
            IconButton(onClick = actions::switchKeyboard) {
                Icon(Icons.Filled.Keyboard, contentDescription = stringResource(R.string.ime_switch_keyboard))
            }
        }
        IconButton(onClick = actions::paste) {
            Icon(Icons.Filled.ContentPaste, contentDescription = stringResource(R.string.ime_paste_field))
        }
        IconButton(onClick = actions::backspace) {
            Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = stringResource(R.string.ime_backspace))
        }
        IconButton(onClick = actions::enter) {
            Icon(Icons.AutoMirrored.Filled.KeyboardReturn, contentDescription = stringResource(R.string.ime_enter))
        }
    }
}

@Composable
private fun DraftArea(state: KeyboardUiState, actions: KeyboardActions) {
    val busy = state.phase != KeyboardPhase.Idle && state.phase != KeyboardPhase.Recording
    // Four controls on the right: microphone, pull in, paste, clear/undo.
    Row(Modifier.fillMaxWidth().height(216.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = state.draft.text,
            onValueChange = actions::edit,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            enabled = !busy,
            placeholder = { Text(stringResource(R.string.ime_draft_placeholder)) },
        )
        Column(
            Modifier.fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val recording = state.phase == KeyboardPhase.Recording
            FilledTonalIconButton(onClick = actions::mic, enabled = !busy, modifier = Modifier.size(56.dp)) {
                Icon(
                    if (recording) Icons.Filled.Stop else Icons.Filled.Mic,
                    contentDescription = stringResource(if (recording) R.string.ime_mic_stop else R.string.ime_mic),
                    tint = if (recording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            IconButton(onClick = actions::pullIn, enabled = !busy && !recording) {
                Icon(Icons.Filled.Download, contentDescription = stringResource(R.string.ime_pull_in))
            }
            IconButton(onClick = actions::paste, enabled = !busy && !recording) {
                Icon(Icons.Filled.ContentPaste, contentDescription = stringResource(R.string.ime_paste))
            }
            if (state.draft.undo != null) {
                IconButton(onClick = actions::undo, enabled = !busy) {
                    Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = stringResource(R.string.ime_undo))
                }
            } else {
                IconButton(onClick = actions::clear, enabled = !busy && !state.draft.isEmpty) {
                    Icon(Icons.Filled.Clear, contentDescription = stringResource(R.string.ime_clear))
                }
            }
        }
    }
    StatusLine(state, actions)
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.showSwitchKey) {
            IconButton(onClick = actions::switchKeyboard) {
                Icon(Icons.Filled.Keyboard, contentDescription = stringResource(R.string.ime_switch_keyboard))
            }
        }
        IconButton(onClick = actions::backspace) {
            Icon(Icons.AutoMirrored.Filled.Backspace, contentDescription = stringResource(R.string.ime_backspace))
        }
        IconButton(onClick = actions::enter) {
            Icon(Icons.AutoMirrored.Filled.KeyboardReturn, contentDescription = stringResource(R.string.ime_enter))
        }
        FilledTonalButton(
            onClick = actions::process,
            enabled = state.phase == KeyboardPhase.Idle && !state.draft.isEmpty,
            modifier = Modifier.weight(1f),
        ) { Text(stringResource(R.string.ime_process)) }
        Button(
            onClick = actions::typeIn,
            enabled = state.phase == KeyboardPhase.Idle && state.draft.text.isNotEmpty(),
            modifier = Modifier.weight(1f),
        ) { Text(stringResource(R.string.ime_type_in)) }
    }
}

@Composable
private fun StatusLine(state: KeyboardUiState, actions: KeyboardActions) {
    val text = when {
        state.phase == KeyboardPhase.Recording -> stringResource(R.string.ime_status_recording)
        state.phase == KeyboardPhase.Transcribing -> stringResource(R.string.ime_status_transcribing)
        state.phase == KeyboardPhase.Processing -> stringResource(R.string.ime_status_processing)
        state.micDenied -> stringResource(R.string.ime_status_mic_permission)
        state.issue != null -> stringResource(issueText(state.issue))
        state.draft.replaces?.selection == true -> stringResource(R.string.ime_status_replaces_selection)
        state.draft.replaces != null -> stringResource(R.string.ime_status_replaces_field)
        else -> null
    } ?: return
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.phase == KeyboardPhase.Transcribing || state.phase == KeyboardPhase.Processing) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        }
        Text(
            text,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = if (state.issue != null && state.phase == KeyboardPhase.Idle) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (state.phase != KeyboardPhase.Idle) {
            Box { TextButton(onClick = actions::cancel) { Text(stringResource(R.string.action_cancel)) } }
        }
    }
}

private fun issueText(issue: KeyboardIssue): Int = when (issue) {
    KeyboardIssue.NoEndpoint -> R.string.ime_issue_no_endpoint
    KeyboardIssue.NotOffered -> R.string.ime_issue_not_offered
    KeyboardIssue.SignIn -> R.string.ime_issue_sign_in
    KeyboardIssue.TooLong -> R.string.ime_issue_too_long
    KeyboardIssue.FieldTooLong -> R.string.ime_issue_field_too_long
    KeyboardIssue.FieldUnreadable -> R.string.ime_issue_field_unreadable
    KeyboardIssue.Busy -> R.string.ime_issue_busy
    KeyboardIssue.Unavailable -> R.string.ime_issue_unavailable
    KeyboardIssue.Failed -> R.string.ime_issue_failed
    KeyboardIssue.ClipboardEmpty -> R.string.ime_issue_clipboard_empty
    KeyboardIssue.PasteTooLong -> R.string.ime_issue_paste_too_long
}
