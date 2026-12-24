package dev.phrasematch.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.lookup.MobileFailure

/** What the lookup surface says when a lookup gave no answer (GH-58/8).
 *
 *  Every [MobileFailure] carries a resource-backed message that names the
 *  situation and — for the retryable ones — that trying again is a real
 *  option; the backend's own code stays out of the sentence, because the log
 *  carries it and a screen reader should hear the situation, not a token.
 *
 *  The retry control exists exactly when the failure is retryable *and* the
 *  caller handed a retry callback (AC7): a non-retryable failure such as
 *  refused input offers nothing to press that could only hit the same wall
 *  again, and a retryable failure whose host offers no retry simply says what
 *  went wrong. A storage failure is rendered *beside* the completed card by
 *  the caller — the lookup succeeded, so the warning never replaces its
 *  result (AC9). */
@Composable
fun FailureMessage(
    failure: MobileFailure,
    onRetry: (() -> Unit)?,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = failureMessage(failure),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.testTag("failure.message"),
        )
        if (onRetry != null && failure.retryable) {
            Button(
                onClick = onRetry,
                modifier = Modifier.testTag("lookup.retry"),
            ) { Text(stringResource(R.string.lookup_retry)) }
        }
    }
}

/** The user-facing reason for one failure. The wording is this build's own:
 *  the shared vectors decide retryability, [LocalizedFailure] decides which
 *  localized resource says what, and the strings decide how it reads in each
 *  language. The backend's own code never reaches the screen. */
@Composable
private fun failureMessage(failure: MobileFailure): String =
    stringResource(LocalizedFailure.messageId(failure))
