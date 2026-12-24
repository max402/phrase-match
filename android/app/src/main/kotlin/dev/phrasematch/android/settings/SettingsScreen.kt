package dev.phrasematch.android.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.TargetVisibility

/** The Settings screen: enter or clear the backend URL and pick the visible
 *  target languages.
 *
 *  [onSave] receives the whole candidate value — clearing the URL field (or
 *  pressing Clear backend) sends a null `baseUrl`, an *explicit* clear, not a
 *  return to defaults. [error] carries the host-app's already-localized
 *  explanation of a rejected save (validation, installed cleartext policy, or
 *  persistence failure); it names the host at most, never credentials. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    onSave: (AppSettings) -> Unit,
    onBack: () -> Unit,
    error: String? = null,
) {
    // Keyed on the persisted value: a save that lands (from this screen or
    // another activity) reseeds the editor, while a rejected save leaves the
    // typed value and choice untouched.
    var urlText by rememberSaveable(settings) { mutableStateOf(settings.baseUrl.orEmpty()) }
    var targets by rememberSaveable(settings) { mutableStateOf(settings.targets) }

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            // GH-58/13: the screen scrolls and pads for the software
            // keyboard, so every field and control stays reachable at any
            // font scale and with the keyboard open.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.semantics { heading() },
                )

                TextField(
                    value = urlText,
                    onValueChange = { urlText = it },
                    label = { Text(stringResource(R.string.settings_backend)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("settings.url"),
                )

                Text(
                    text = stringResource(R.string.settings_targets_label),
                    modifier = Modifier.semantics { heading() },
                )
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TargetRow(
                        label = stringResource(R.string.settings_target_both),
                        selected = targets == TargetVisibility.BOTH,
                        onSelect = { targets = TargetVisibility.BOTH },
                        tag = "settings.targets.both",
                    )
                    TargetRow(
                        label = stringResource(R.string.settings_target_german),
                        selected = targets == TargetVisibility.GERMAN,
                        onSelect = { targets = TargetVisibility.GERMAN },
                        tag = "settings.targets.german",
                    )
                    TargetRow(
                        label = stringResource(R.string.settings_target_english),
                        selected = targets == TargetVisibility.ENGLISH,
                        onSelect = { targets = TargetVisibility.ENGLISH },
                        tag = "settings.targets.english",
                    )
                }

                if (error != null) {
                    // The rejection (GH-58/13): named text, never color
                    // alone, announced once, on change.
                    Text(
                        text = error,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .testTag("settings.error")
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }

                // GH-58/13: the action row wraps so Save, Clear backend and
                // Back stay reachable when a 2.0 font scale no longer fits
                // them on one line of a phone-sized viewport.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = {
                            val trimmed = urlText.trim()
                            onSave(
                                settings.copy(
                                    baseUrl = trimmed.ifEmpty { null },
                                    targets = targets,
                                ),
                            )
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("settings.save"),
                    ) { Text(stringResource(R.string.settings_save)) }

                    Button(
                        onClick = { onSave(settings.copy(baseUrl = null, targets = targets)) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("settings.clear"),
                    ) { Text(stringResource(R.string.settings_clear)) }

                    TextButton(
                        onClick = onBack,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("settings.back"),
                    ) { Text(stringResource(R.string.settings_back)) }
                }
            }
        }
    }
}

/** One target choice (GH-58/13): the whole labeled row is the single tap
 *  target — at least 48 × 48 dp — announced as a radio button carrying its
 *  label, so the control has an accessible name and a larger target than
 *  the bare radio dot. */
@Composable
private fun TargetRow(label: String, selected: Boolean, onSelect: () -> Unit, tag: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton)
            .testTag(tag),
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(text = label)
    }
}
