package dev.phrasematch.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.configuration.TargetVisibility

/** The target-language switch that sits on a card (GH-251): the same three
 *  choices Settings offers — Both, German, English — right beside the result,
 *  so the visible targets can be switched without opening Settings.
 *
 *  Stateless: [targets] is the current value, marked selected on its option,
 *  and every tap is [onSelect] with the tapped option. What a selection does
 *  next — persisting it through the container, keeping the session and any
 *  running lookup — is the host's; filtering the card is display-only. */
@Composable
fun TargetSelector(targets: TargetVisibility, onSelect: (TargetVisibility) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TargetOption(
            label = stringResource(R.string.target_selector_both),
            selected = targets == TargetVisibility.BOTH,
            tag = "target.both",
            onSelect = { onSelect(TargetVisibility.BOTH) },
        )
        TargetOption(
            label = stringResource(R.string.target_selector_german),
            selected = targets == TargetVisibility.GERMAN,
            tag = "target.german",
            onSelect = { onSelect(TargetVisibility.GERMAN) },
        )
        TargetOption(
            label = stringResource(R.string.target_selector_english),
            selected = targets == TargetVisibility.ENGLISH,
            tag = "target.english",
            onSelect = { onSelect(TargetVisibility.ENGLISH) },
        )
    }
}

/** One option row: a radio whose selection mirrors [selected], and the whole
 *  row is the tap target. The selection is also a semantics property, so a UI
 *  test can read which option the current value marks without reading pixels. */
@Composable
private fun TargetOption(label: String, selected: Boolean, tag: String, onSelect: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .semantics(mergeDescendants = false) { this.selected = selected }
            .testTag(tag),
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Text(text = label)
    }
}