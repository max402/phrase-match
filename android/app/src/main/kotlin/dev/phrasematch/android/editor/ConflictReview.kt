package dev.phrasematch.android.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.ui.CardDetail

/** The comparison a conflict or a deliberate reload puts on screen
 *  (GH-128, part of #58): the writer's retained draft and the current stored
 *  card, rendered as two labelled sections that are distinct by construction —
 *  the draft section is the draft's own content under the *stored* card's
 *  identity, the persisted section is the card exactly as the read found it.
 *  Both targets render in both sections whatever the app's target visibility
 *  is, because the comparison is about the whole card the PUT would replace.
 *
 *  [structureMatches] is the ViewModel's own verdict
 *  ([CardEditorViewModel.structureMatchesPersisted]): when the stored card's
 *  entries no longer match the draft's list structure, the divergence is said
 *  here beside the comparison — the validation list carries the same verdict
 *  as issues, and Save stays disabled. */
@Composable
fun ConflictReview(
    draft: CardContent,
    persisted: CardEnvelope,
    structureMatches: Boolean,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("editor.conflict"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!structureMatches) {
            // The structure verdict (GH-58/13): named text, never color
            // alone, announced once, on change.
            Text(
                text = stringResource(R.string.editor_structure_diverged),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .testTag("editor.structure.diverged")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        // The two sections are told apart by their localized heading first
        // (GH-58/13): heading semantics make each section navigable and
        // nameable, so the writer's draft and the stored card stay
        // distinguishable audibly as well as visually.
        Text(
            text = stringResource(R.string.editor_draft_section),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier
                .testTag("editor.comparison.draft.heading")
                .semantics { heading() },
        )
        CardDetail(
            card = persisted.copy(content = draft),
            targets = TargetVisibility.BOTH,
            modifier = Modifier.testTag("editor.comparison.draft"),
        )

        Text(
            text = stringResource(R.string.editor_persisted_section),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier
                .testTag("editor.comparison.persisted.heading")
                .semantics { heading() },
        )
        CardDetail(
            card = persisted,
            targets = TargetVisibility.BOTH,
            modifier = Modifier.testTag("editor.comparison.persisted"),
        )
    }
}