package dev.phrasematch.android.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R
import dev.phrasematch.android.configuration.TargetVisibility

/** The first-launch screen: pick the source language to write in (a radio
 *  list over [SUPPORTED_SOURCE_LANGUAGES], [preselectedSource] selected) and
 *  the target languages to see (two checkboxes, both checked at the start).
 *  [onContinue] receives the choice — Continue is disabled while no target
 *  is checked, so "none" is never a choice. [error] carries the host's
 *  explanation of a rejected save; the screen stays up over it.
 *
 *  The choices live in `rememberSaveable`: a rotation or a process death
 *  during onboarding keeps what was picked. */
@Composable
fun OnboardingScreen(
    preselectedSource: String,
    onContinue: (source: String, targets: TargetVisibility) -> Unit,
    error: String? = null,
) {
    var source by rememberSaveable { mutableStateOf(preselectedSource) }
    var germanChecked by rememberSaveable { mutableStateOf(true) }
    var englishChecked by rememberSaveable { mutableStateOf(true) }

    val targets: TargetVisibility? = when {
        germanChecked && englishChecked -> TargetVisibility.BOTH
        germanChecked -> TargetVisibility.GERMAN
        englishChecked -> TargetVisibility.ENGLISH
        else -> null
    }

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.onboarding_title),
                    style = MaterialTheme.typography.headlineSmall,
                )

                Text(
                    text = stringResource(R.string.onboarding_source_label),
                    style = MaterialTheme.typography.titleMedium,
                )
                SUPPORTED_SOURCE_LANGUAGES.forEach { code ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        RadioButton(
                            selected = source == code,
                            onClick = { source = code },
                            modifier = Modifier.testTag("onboarding.source.$code"),
                        )
                        Text(text = sourceLabel(code))
                    }
                }

                Text(
                    text = stringResource(R.string.onboarding_target_label),
                    style = MaterialTheme.typography.titleMedium,
                )
                TargetCheckRow(
                    label = stringResource(R.string.onboarding_target_german),
                    checked = germanChecked,
                    onCheckedChange = { germanChecked = it },
                    tag = "onboarding.target.german",
                )
                TargetCheckRow(
                    label = stringResource(R.string.onboarding_target_english),
                    checked = englishChecked,
                    onCheckedChange = { englishChecked = it },
                    tag = "onboarding.target.english",
                )

                if (error != null) {
                    Text(
                        text = error,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("onboarding.error"),
                    )
                }

                Button(
                    onClick = { targets?.let { onContinue(source, it) } },
                    enabled = targets != null,
                    modifier = Modifier.testTag("onboarding.continue"),
                ) { Text(stringResource(R.string.onboarding_continue)) }
            }
        }
    }
}

/** The localized label of one supported source language. A language without
 *  an entry of its own falls back to its code, so adding a supported source
 *  is a list entry and a string — never a crash or a blank row. */
@Composable
private fun sourceLabel(code: String): String = when (code) {
    "ru" -> stringResource(R.string.onboarding_source_russian)
    else -> code
}

@Composable
private fun TargetCheckRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tag: String,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(tag),
        )
        Text(text = label)
    }
}