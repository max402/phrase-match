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
import dev.phrasematch.android.contract.CardTarget

/** The named-language section for one target (GH-58/6): a heading, every
 *  variant ranked by its original array index plus one, and the warnings.
 *
 *  The empty-optional rule lives here: a target whose `warnings` array is
 *  empty renders no warnings heading and no warning entries at all — the
 *  heading appears only when there is something under it. Variants always
 *  render in their original array order; the component is stateless and
 *  reusable inside a parent scroll container. */
@Composable
fun TargetSection(target: CardTarget) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // The section heading (GH-58/13): a semantic heading so a screen
        // reader can navigate to it, announced before the variants below.
        Text(
            text = targetLanguageLabel(target.language),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier
                .testTag("card.target.heading")
                .semantics { heading() },
        )

        target.variants.forEachIndexed { index, variant ->
            VariantCard(variant = variant, rank = index + 1, language = target.language)
        }

        if (target.warnings.isNotEmpty()) {
            Text(
                text = stringResource(R.string.card_warnings_label),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .testTag("card.warnings.heading")
                    .semantics { heading() },
            )
            target.warnings.forEachIndexed { index, warning ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp)
                        .testTag("card.warning.$index"),
                ) {
                    Text(
                        text = warning.phrase,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("card.warning.phrase"),
                    )
                    Text(
                        text = warning.note,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("card.warning.note"),
                    )
                }
            }
        }
    }
}

/** The named language heading shared by target sections and previews. The
 *  two contract languages carry their localized names; any other label
 *  (impossible through the wire validators, possible through direct
 *  construction) renders as-is rather than being dropped. */
@Composable
internal fun targetLanguageLabel(language: String): String = when (language) {
    "de" -> stringResource(R.string.card_language_german)
    "en" -> stringResource(R.string.card_language_english)
    else -> language
}