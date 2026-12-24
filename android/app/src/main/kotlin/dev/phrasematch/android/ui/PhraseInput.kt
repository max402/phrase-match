package dev.phrasematch.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.phrasematch.android.R

/** The editable phrase field and its explicit submit control (GH-58/8).
 *
 *  Two controls, one door: the keyboard's Search action
 *  ([ImeAction.Search], routed through [onSubmit]) and the visible Look up
 *  button call the *same* [onSubmit] callback, so a submission is always an
 *  explicit act the user asked for — never typing, never the paste menu, and
 *  never the clipboard, which this composable never reads programmatically.
 *  Text changes travel through [onChange] alone: they never submit
 *  (AC1, AC2).
 *
 *  The phrase is the owner's value, so nothing here clears it: a submission,
 *  a failure and a cancellation all leave the typed text on screen. The
 *  field keeps standard Android editing and the native paste menu. */
@Composable
fun PhraseInput(
    phrase: String,
    onChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextField(
            value = phrase,
            onValueChange = onChange,
            label = { Text(stringResource(R.string.lookup_input)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("lookup.input"),
        )
        Button(
            onClick = onSubmit,
            // GH-58/13: the 48 × 48 dp minimum interactive target.
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("lookup.submit"),
        ) { Text(stringResource(R.string.lookup_submit)) }
    }
}
