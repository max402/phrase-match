package dev.phrasematch.android.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.ui.CardDetail
import dev.phrasematch.android.ui.FailureMessage
import dev.phrasematch.android.ui.TargetSelector
import java.util.UUID

/** The opened history card (GH-127, part of #58): the selected card rendered
 *  with the shared [CardDetail], and a pure state renderer over
 *  [HistoryScreenState]. The selection is the state's own — the card the row
 *  tap selected, at its newest cached revision the instant it was tapped and
 *  refreshed to the current revision only when the network is there.
 *
 *  A cached selection is the whole answer offline (AC3): the card renders
 *  from the cache and the Edit action is not offered at all, because the
 *  edit path needs the backend. Online, a shown completed card carries the
 *  editor action with the card's own UUID. A selection with no cached
 *  snapshot says so — beside its failure when the fetch also failed, which
 *  stays visible rather than replacing anything. */
@Composable
fun HistoryCardScreen(
    state: HistoryScreenState,
    targets: TargetVisibility,
    onEdit: (UUID) -> Unit,
    onBack: () -> Unit,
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
        Button(
            onClick = onBack,
            // GH-58/13: the 48 × 48 dp minimum interactive target.
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("history.card.back"),
        ) { Text(stringResource(R.string.history_back)) }

        state.cardFailure?.let { failure ->
            // The selection's own verdict, said beside whatever is still
            // shown; this screen offers no retry of its own.
            FailureMessage(failure = failure, onRetry = null)
        }

        val card = state.selectedCard
        when {
            card != null -> {
                // The target switch (GH-251) appears only with a card to
                // filter and only where the host supplied the callback; with
                // no selection there is nothing on screen to switch. It sits
                // above the card, as on the lookup screen.
                if (onTargetsChange != null) {
                    TargetSelector(targets = targets, onSelect = onTargetsChange)
                }
                CardDetail(
                    card = card,
                    targets = targets,
                    modifier = Modifier.testTag("history.card"),
                )
                // Edit only for an online completed selection (AC3): the card
                // is shown and the backend is there to save over.
                if (!state.offline) {
                    Button(
                        onClick = { onEdit(UUID.fromString(card.id)) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("card.edit"),
                    ) { Text(stringResource(R.string.card_edit)) }
                }
            }

            state.loadingCard -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    // Explicit in-progress text with a polite live region
                    // (GH-58/13): announced once, on change.
                    modifier = Modifier
                        .testTag("history.card.loading")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(
                        text = stringResource(R.string.history_card_loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }

            else -> {
                Text(
                    text = stringResource(R.string.history_card_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.testTag("history.card.unavailable"),
                )
            }
        }
    }
}