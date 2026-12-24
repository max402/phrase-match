package dev.phrasematch.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.contract.PreviewEvent

/** The provisional lookup result shown while the card is still being
 *  generated (GH-58/6): an explicit preliminary label, the preview meaning,
 *  and — only when the preview's language is visible under [targets] — the
 *  one previewed variant.
 *
 *  When the language is hidden, the preliminary meaning and a waiting
 *  indicator remain and the hidden variant is not rendered at all: the
 *  variant's phrase, register, closeness note and example never reach the
 *  composition, so nothing about the hidden target leaks. The visibility
 *  decision uses the same [CardPresentation.isLanguageVisible] rule that
 *  filters the finished card's targets. */
@Composable
fun PreviewCard(preview: PreviewEvent, targets: TargetVisibility, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.lookup_provisional),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier
                .testTag("preview.preliminary")
                .semantics { liveRegion = LiveRegionMode.Polite },
        )

        Text(
            text = preview.meaning,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.testTag("preview.meaning"),
        )

        if (CardPresentation.isLanguageVisible(preview.language, targets)) {
            // A target heading like every other (GH-58/13): heading
            // semantics, announced before the previewed variant.
            Text(
                text = targetLanguageLabel(preview.language),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier
                    .testTag("preview.target.heading")
                    .semantics { heading() },
            )
            VariantCard(variant = preview.variant, rank = 1, language = preview.language)
        } else {
            // A meaningful status change: the hidden target is still being
            // generated. Polite live region so the wait is announced once,
            // on change — not on every recomposition (GH-58/13).
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .testTag("preview.waiting")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
                Text(
                    text = stringResource(R.string.card_waiting_label),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}