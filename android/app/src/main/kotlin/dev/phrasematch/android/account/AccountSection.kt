package dev.phrasematch.android.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R

/** The Settings account section (GH-257, part of #4): the one entry point a
 *  writer signs in from.
 *
 *  A signed-in session shows only the `account.signedIn` text — the sign-in
 *  button is gone, not disabled. While signed out, the `account.signIn`
 *  button starts the exchange through [onSignIn]; it is disabled while an
 *  attempt is in flight, and disabled outright when the build carries no
 *  Google client id ([AccountUiState.configured] false), where the section
 *  also says the feature is not configured (`account.notConfigured`).
 *  [AccountUiState.failed] shows the generic `account.error` text; a user
 *  cancellation sets nothing, so it shows nothing here either.
 *
 *  GH-299: [AccountUiState.restoreOffered] opens the `account.restore.dialog`
 *  asking whether to restore the deleted account. [onRestore] is the
 *  confirmation and [onDecline] both the cancel button and a dismissal of the
 *  dialog: leaving the question unanswered restores nothing. */
@Composable
fun AccountSection(
    state: AccountUiState,
    onSignIn: () -> Unit,
    onRestore: () -> Unit = {},
    onDecline: () -> Unit = {},
) {
    MaterialTheme {
        Surface {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.account_title),
                    style = MaterialTheme.typography.titleMedium,
                )

                if (state.signedIn) {
                    Text(
                        text = stringResource(R.string.account_signed_in),
                        modifier = Modifier.testTag("account.signedIn"),
                    )
                } else {
                    Button(
                        onClick = onSignIn,
                        enabled = state.configured && !state.inProgress,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("account.signIn"),
                    ) { Text(stringResource(R.string.account_sign_in)) }

                    if (!state.configured) {
                        Text(
                            text = stringResource(R.string.account_not_configured),
                            modifier = Modifier.testTag("account.notConfigured"),
                        )
                    }
                }

                if (state.failed) {
                    Text(
                        text = stringResource(R.string.account_error),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("account.error"),
                    )
                }
            }
        }

        if (state.restoreOffered) {
            // GH-299: the account's deletion is still inside its recovery
            // window. Only the confirmation restores anything: cancelling and
            // dismissing both leave the writer on the session this device has.
            AlertDialog(
                onDismissRequest = onDecline,
                title = {
                    Text(
                        text = stringResource(R.string.account_restore_title),
                        modifier = Modifier.semantics { heading() },
                    )
                },
                text = { Text(stringResource(R.string.account_restore_message)) },
                confirmButton = {
                    TextButton(
                        onClick = onRestore,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("account.restore.confirm"),
                    ) { Text(stringResource(R.string.account_restore_confirm)) }
                },
                dismissButton = {
                    TextButton(
                        onClick = onDecline,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("account.restore.cancel"),
                    ) { Text(stringResource(R.string.account_restore_cancel)) }
                },
                modifier = Modifier.testTag("account.restore.dialog"),
            )
        }
    }
}
