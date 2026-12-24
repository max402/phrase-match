package dev.phrasematch.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.contract.CardEnvelope

/** The completed card, rendered for lookup results and history (GH-58/6):
 *  the source phrase, the meaning, the target sections selected by
 *  [targets], every usage note, and the origin status with its note.
 *
 *  The target sections come from [CardPresentation.visibleTargets], which
 *  filters a copy — [card] itself is never modified. Optional sections keep
 *  their rule: an empty `usageNotes` array renders no usage-notes heading,
 *  and each target section suppresses its own empty warnings heading. The
 *  imagery and unknown origin statuses carry distinct labels so the two are
 *  always tellable apart. Stateless and reusable inside a parent scroll
 *  container — [modifier] is where the caller supplies its own layout. */
@Composable
fun CardDetail(card: CardEnvelope, targets: TargetVisibility, modifier: Modifier = Modifier) {
    val content = card.content

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // The card's title and every section heading below carry heading
        // semantics (GH-58/13), so a screen reader can navigate the card by
        // heading in its reading order.
        Text(
            text = content.source.phrase,
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier
                .testTag("card.source.phrase")
                .semantics { heading() },
        )

        Text(
            text = stringResource(R.string.card_meaning_label),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.secondary,
        )
        Text(
            text = content.meaning,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.testTag("card.meaning"),
        )

        if (content.usageNotes.isNotEmpty()) {
            Text(
                text = stringResource(R.string.card_usage_notes_label),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier
                    .testTag("card.usageNotes.heading")
                    .semantics { heading() },
            )
            content.usageNotes.forEachIndexed { index, note ->
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("card.usageNote.$index"),
                )
            }
        }

        CardPresentation.visibleTargets(content, targets).forEach { target ->
            TargetSection(target = target)
        }

        Text(
            text = stringResource(R.string.card_origin_label),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier
                .testTag("card.origin.heading")
                .semantics { heading() },
        )
        Text(
            text = originStatusLabel(content.origin.status),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("card.origin.status"),
        )
        Text(
            text = content.origin.note,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("card.origin.note"),
        )
    }
}

/** The origin status label. The two contract statuses map to distinct
 *  localized labels; a status outside the contract set (only reachable by
 *  direct construction, never through the wire validators) renders as-is
 *  rather than being conflated with either known label. */
@Composable
private fun originStatusLabel(status: String): String = when (status) {
    "imagery" -> stringResource(R.string.card_origin_status_imagery)
    "unknown" -> stringResource(R.string.card_origin_status_unknown)
    else -> status
}