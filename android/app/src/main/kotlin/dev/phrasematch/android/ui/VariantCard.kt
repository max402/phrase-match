package dev.phrasematch.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
 *  Stateless and reusable inside any parent scroll container.
 *
 *  [language] (GH-58/13) is the target's language code when the caller
 *  knows it: the rank line then also carries a localized screen-reader
 *  announcement — the target language, the one-based rank and the phrase,
 *  in that order — so TalkBack states what and where before the register,
 *  closeness note and example follow. The visible rank text is untouched;
 *  the announcement is an addition, never a replacement. */
@Composable
fun VariantCard(
    variant: CardVariant,
    rank: Int,
    language: String? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
    ) {
        Text(
            text = stringResource(R.string.card_variant_rank, rank),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .testTag("card.variant.rank")
                .variantAnnouncement(language, rank, variant),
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

/** One ranked counterpart line the host made openable (#260): the fields a
 *  stored projection answers for one counterpart, in the shape this layer owns.
 *  [edgeId] is the stable directed edge the counterpart was projected through,
 *  [rank] its position in the projection's array plus one as the caller derived
 *  it, [language] the counterpart's language, [displayText] the expression and
 *  [gloss] the one-sentence meaning of the sense the edge points at.
 *
 *  The sense id that edge points at is deliberately absent: this line renders and
 *  gets tapped, and turning a tap into a request for another stored sense is the
 *  host's decision, so the open action arrives as a callback that names nothing
 *  this layer has to know. */
data class OpenableCounterpart(
    val edgeId: String,
    val rank: Int,
    val language: String,
    val displayText: String,
    val gloss: String,
)

/** One ranked counterpart of a stored sense projection (#260), rendered as the
 *  ranked line it is and made clickable: the whole row is one control whose
 *  action is the caller's [onOpen] — opening the sense the counterpart points at
 *  is the host's decision, not this composable's — and whose test tag names the
 *  edge it was projected through, `counterpart.open.<edgeId>`.
 *
 *  [OpenableCounterpart.rank] is supplied by the caller for the same reason
 *  [VariantCard] takes a rank argument: the served order is decided elsewhere and
 *  this composable renders the value it is given. The expression text and the
 *  meaning are shown verbatim and wrap at the available width.
 *
 *  GH-58/13: the row is a named button that measures at least 48 dp tall, and its
 *  accessible announcement — the counterpart language, its rank and the
 *  expression, in that order — travels with it as a content description, so the
 *  row states what and where before its meaning follows. Stateless, and reusable
 *  inside any parent scroll container. */
@Composable
fun VariantCard(
    counterpart: OpenableCounterpart,
    onOpen: () -> Unit,
) {
    val announcement = stringResource(
        R.string.a11y_counterpart_announcement,
        targetLanguageLabel(counterpart.language),
        counterpart.rank,
        counterpart.displayText,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onOpen)
            .heightIn(min = 48.dp)
            .padding(vertical = 6.dp)
            .semantics { contentDescription = announcement }
            .testTag("counterpart.open.${counterpart.edgeId}"),
    ) {
        Text(
            text = stringResource(R.string.card_variant_rank, counterpart.rank),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.testTag("counterpart.rank"),
        )
        Text(
            text = counterpart.displayText,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.testTag("counterpart.text"),
        )
        Text(
            text = counterpart.gloss,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.testTag("counterpart.gloss"),
        )
    }
}

/** The variant's screen-reader announcement, attached to the rank line:
 *  the localized target-language name, the one-based rank and the phrase —
 *  equivalent accessible information the visible rank text alone cannot
 *  carry, added alongside it rather than replacing it. */
@Composable
private fun Modifier.variantAnnouncement(
    language: String?,
    rank: Int,
    variant: CardVariant,
): Modifier = if (language == null) {
    this
} else {
    val announcement = stringResource(
        R.string.a11y_variant_announcement,
        targetLanguageLabel(language),
        rank,
        variant.phrase,
    )
    this.semantics { contentDescription = announcement }
}
