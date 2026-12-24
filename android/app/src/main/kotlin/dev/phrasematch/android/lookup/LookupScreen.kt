package dev.phrasematch.android.lookup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.ui.LookupResult
import dev.phrasematch.android.ui.PhraseInput
import java.util.UUID

/** The lookup screen (GH-58/8): the phrase input, the one control that stops
 *  work in progress, and the result surface — a pure state renderer over
 *  [LookupScreenState]. Every fact on screen comes from the state; every
 *  interaction is a callback the host supplied.
 *
 *  Cancellation is shown exactly while work is active — a submission in
 *  flight or a provisional result streaming (AC3) — and pressing it is the
 *  owner's `cancel()`: the snapshot the submission read stays, and the frames
 *  the retired stream still sends land nowhere.
 *
 *  The screen scrolls and pads for the software keyboard, so the input and
 *  its Look up button stay reachable no matter how much of the window the
 *  keyboard takes (AC10).
 *
 *  An unconfigured submission (`MobileFailure.NotConfigured`) offers the
 *  navigation to Settings beside the failure message (AC8); every other
 *  failure is the result surface's to render. */
@Composable
fun LookupScreen(
    state: LookupScreenState,
    targets: TargetVisibility,
    onPhraseChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onEdit: (UUID) -> Unit,
    onSettings: () -> Unit,
    onTargetsChange: ((TargetVisibility) -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PhraseInput(
            phrase = state.phrase,
            onChange = onPhraseChange,
            onSubmit = onSubmit,
        )

        if (state.lookup is LookupState.Submitting || state.lookup is LookupState.Provisional) {
            Button(
                onClick = onCancel,
                // GH-58/13: the 48 × 48 dp minimum interactive target.
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("lookup.cancel"),
            ) { Text(stringResource(R.string.lookup_cancel)) }
        }

        LookupResult(
            state = state,
            targets = targets,
            onRetry = onRetry,
            onEdit = onEdit,
            onTargetsChange = onTargetsChange,
        )

        if (state.failure is MobileFailure.NotConfigured) {
            // The fix for "no backend" is a backend, and this is the way to
            // one from right here beside the refusal.
            Button(
                onClick = onSettings,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("navigation.settings"),
            ) { Text(stringResource(R.string.settings_open)) }
        }
    }
}
