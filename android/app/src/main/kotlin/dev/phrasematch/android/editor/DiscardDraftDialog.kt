package dev.phrasematch.android.editor

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.phrasematch.android.R

/** The confirmation a dirty back navigation goes through (GH-128, part of
 *  #58). Cancelling — dismissing the dialog, pressing outside it, or choosing
 *  *Keep editing* — changes nothing: the editor stays exactly as the writer
 *  left it, draft and all. Confirming is the only way past the dialog, and
 *  the host's back navigation then runs. */
@Composable
fun DiscardDraftDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.editor_discard_title)) },
        text = { Text(stringResource(R.string.editor_discard_message)) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("editor.discard.confirm"),
            ) { Text(stringResource(R.string.editor_discard_confirm)) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("editor.discard.dismiss"),
            ) { Text(stringResource(R.string.editor_discard_dismiss)) }
        },
        modifier = Modifier.testTag("editor.discard"),
    )
}