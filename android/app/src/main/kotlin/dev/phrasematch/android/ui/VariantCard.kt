package dev.phrasematch.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.contract.CardVariant

/** One ranked equivalent expression inside a target section (GH-58/6).
 *
 *  [rank] is the variant's position in its target's original array plus
 *  one, supplied by the caller so the ranking stays a presentation concern:
 *  this composable renders the value it is given and reads nothing else.
 *  Every field is displayed with its own labeled line; all text wraps at
 *  the available width (no maximum line count, no ellipsis), and every
 *  style comes from the theme so it scales with the user's font setting.
 *  Stateless and reusable inside any parent scroll container. */
@Composable
fun VariantCard(variant: CardVariant, rank: Int) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
    ) {
        Text(
            text = stringResource(R.string.card_variant_rank, rank),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.testTag("card.variant.rank"),
        )
        Text(
            text = variant.phrase,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.testTag("card.variant.phrase"),
        )
        Text(
            text = stringResource(R.string.card_variant_register, variant.register),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("card.variant.register"),
        )
        Text(
            text = stringResource(R.string.card_variant_closeness, variant.closenessNote),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("card.variant.closeness"),
        )
        Text(
            text = stringResource(R.string.card_variant_example, variant.example),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag("card.variant.example"),
        )
    }
}