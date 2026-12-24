package dev.phrasematch.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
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
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.lookup.LookupState
import dev.phrasematch.android.lookup.LookupScreenState
import java.util.UUID

/** The result surface of the lookup screen (GH-58/8): one switch over the
 *  screen state, rendering the delivery states and the cached snapshot as two
 *  independent columns, because they are two independent facts.
 *
 *  - the **delivery** — `submitting` shows indeterminate progress, `provisional`
 *    progress beside the preview card, `complete` the completed card with its
 *    editor action, `failed` the failure message. A stored hit is simply a
 *    `complete` that never passed through a preview and needs no special case
 *    at all (AC4); a provisional card never renders the editor action, so it
 *    cannot open the editor (AC5).
 *  - the **cached snapshot** — whenever the scope holds one that is not already
 *    the card on screen, it stays readable beside whatever the delivery is
 *    doing (AC6): during a refresh, after a failure, and after a cancellation.
 *    It is read-only content: no edit control ever appears on it, so an
 *    offline-only result can never open the editor.
 *
 *  A failure is said *beside* the completed card, never instead of it: a
 *  storage warning means the lookup succeeded and only this device's copy did
 *  not land, so the card stays fully readable under its own warning (AC9).
 *  Retry is offered exactly when the failure is retryable (AC7), and the editor
 *  action exactly when the caller supplied [onEdit] — a host with no editor route
 *  passes null and shows no control that would do nothing.
 *
 *  The target selector (GH-251) appears exactly when the caller supplied
 *  [onTargetsChange] *and* a card is on screen to filter — a preview, a
 *  completed card, or the cached snapshot. One selector serves the whole
 *  surface: the visibility it switches is the surface's, not one card's, so a
 *  completed card beside a cached snapshot never shows two. A host with no
 *  switch of its own passes null and sees no control that would do nothing.
 *
 *  Stateless: everything it shows comes from [state], and every action is a
 *  callback the caller supplied. */
@Composable
fun LookupResult(
    state: LookupScreenState,
    targets: TargetVisibility,
    onRetry: () -> Unit,
    onEdit: ((UUID) -> Unit)?,
    onTargetsChange: ((TargetVisibility) -> Unit)? = null,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val switchTargets = onTargetsChange
        if (switchTargets != null && showsACard(state)) {
            TargetSelector(targets = targets, onSelect = switchTargets)
        }

        when (val lookup = state.lookup) {
            is LookupState.Idle -> Unit

            is LookupState.Submitting -> ProgressRow()

            is LookupState.Provisional -> {
                ProgressRow()
                PreviewCard(
                    preview = lookup.preview,
                    targets = targets,
                    modifier = Modifier.testTag("lookup.preview"),
                )
            }

            is LookupState.Complete -> {
                state.failure?.let { failure ->
                    FailureMessage(
                        failure = failure,
                        onRetry = if (failure.retryable) onRetry else null,
                    )
                }
                CardDetail(
                    card = lookup.result.card,
                    targets = targets,
                    modifier = Modifier.testTag("lookup.complete"),
                )
                // Only a completed card is editable, and only where the caller has
                // an editor to open: the UUID it carries is the card's own — passed
                // to the caller and nothing else.
                if (onEdit != null) {
                    val openEditor = onEdit
                    Button(
                        onClick = { openEditor(UUID.fromString(lookup.result.card.id)) },
                        // GH-58/13: the 48 × 48 dp minimum interactive target.
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("card.edit"),
                    ) { Text(stringResource(R.string.card_edit)) }
                }
            }

            is LookupState.Failed -> {
                val failure = state.failure ?: lookup.failure
                FailureMessage(
                    failure = failure,
                    onRetry = if (failure.retryable) onRetry else null,
                )
            }
        }

        CachedSection(state = state, targets = targets)
    }
}

/** The indeterminate progress of a lookup that has not delivered its answer
 *  yet: shown while a submission is in flight and while a provisional result
 *  is streaming (AC3). */
@Composable
private fun ProgressRow() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        // A meaningful status change with an explicit text (GH-58/13): a
        // polite live region announces it once, on change — the indeterminate
        // progress never depends on color alone, and identical recompositions
        // of the same state do not re-announce.
        modifier = Modifier
            .testTag("lookup.progress")
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp,
        )
        Text(
            text = stringResource(R.string.lookup_looking_up),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.secondary,
        )
    }
}

/** The scope's snapshot for the phrase, whenever it is not already the card
 *  on screen as the delivery's answer — so a completed lookup never renders
 *  the same card twice, and every other state keeps the snapshot readable
 *  beside it. */
@Composable
private fun CachedSection(state: LookupScreenState, targets: TargetVisibility) {
    if (!showsCachedCard(state)) return
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // The cached/offline status (GH-58/13): explicit text naming the
        // copy's status, announced on change through a polite live region —
        // never color alone.
        Text(
            text = stringResource(
                if (state.isRefreshing) R.string.lookup_cached_refreshing
                else R.string.lookup_cached_device,
            ),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier
                .testTag("lookup.cached")
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
        CardDetail(card = requireNotNull(state.cachedCard), targets = targets)
    }
}

/** Whether any card is on screen for the target selector to filter: a
 *  preview, a completed card, or the cached snapshot when it is not the
 *  completed card itself. */
private fun showsACard(state: LookupScreenState): Boolean =
    state.lookup is LookupState.Provisional ||
        state.lookup is LookupState.Complete ||
        showsCachedCard(state)

/** Whether the cached snapshot is on screen as its own readable card. */
private fun showsCachedCard(state: LookupScreenState): Boolean {
    val cached = state.cachedCard ?: return false
    return !isShownAsComplete(cached, state.lookup)
}

/** Whether the on-screen completed card *is* this snapshot. */
private fun isShownAsComplete(cached: CardEnvelope, lookup: LookupState): Boolean =
    lookup is LookupState.Complete && lookup.result.card.id == cached.id
