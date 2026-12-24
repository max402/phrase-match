package dev.phrasematch.android.sharing

import androidx.annotation.StringRes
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.lookup.LookupState
import dev.phrasematch.android.lookup.LookupScreenState
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.ui.LookupResult
import dev.phrasematch.android.ui.PhraseInput

/** The compact lookup screen a hand-off from another app opens (GH-58.11,
 *  issue #85).
 *
 *  It is the lookup screen the writer already knows, shrunk to what returning to
 *  the originating app needs: the same [PhraseInput] with its explicit
 *  submission, the same [LookupResult] surface (whose failure branch is
 *  [FailureMessage][dev.phrasematch.android.ui.FailureMessage], so a shared
 *  lookup and a typed one say the same things in the same words), the same
 *  cancellation while work is active, and one control that the main screen has
 *  no use for — **Done**, which leaves.
 *
 *  Pure state renderer, like every other screen here: everything it shows comes
 *  from [state] plus the host's two extra facts, and every interaction is a
 *  callback the host supplied. It decides nothing and owns nothing — not the
 *  phrase, not the lookup, not the intent it was opened for.
 *
 *  ## The two host-only parts
 *
 *  Both are optional parameters with defaults, so this composable can still be
 *  driven with exactly the contract's arguments.
 *
 *  - [intentError] is a hand-off the host refused: a resource id, because a
 *    malformed intent is surfaced through resources and the shared text must not
 *    be echoed back. It is *not* a [MobileFailure]: nothing was submitted, so
 *    there is no lookup outcome to describe, and inventing one would put words
 *    on a refusal that happened before any phrase rule ran.
 *  - [onSettings] is the offer an unconfigured installation makes beside the
 *    `NotConfigured` refusal — the same door [LookupScreen][dev.phrasematch.android.lookup.LookupScreen]
 *    offers, and the host opens the app's real Settings activity through it.
 *
 *  The result surface is reused whole, with its editor action withheld: this host
 *  passes `onEdit = null`, so a completed shared card shows no Edit control at
 *  all. Editing a card *inside* the compact screen is out of this ticket's scope,
 *  and a control that fired into no editor route would only mislead. */
@Composable
fun SharedLookupScreen(
    state: LookupScreenState,
    targets: TargetVisibility,
    onPhraseChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDone: () -> Unit,
    @StringRes intentError: Int? = null,
    onSettings: () -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (intentError != null) {
            // The hand-off refusal (GH-58/13): named text, announced once,
            // on change — never color alone.
            Text(
                text = stringResource(intentError),
                modifier = Modifier
                    .testTag("share.error")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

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
            // The compact host has no editor route; see the KDoc above.
            onEdit = null,
        )

        if (state.failure is MobileFailure.NotConfigured) {
            Button(
                onClick = onSettings,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("navigation.settings"),
            ) { Text(stringResource(R.string.settings_open)) }
        }

        Button(
            onClick = onDone,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("shared.done"),
        ) { Text(stringResource(R.string.share_done)) }
    }
}
