package dev.phrasematch.android.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.phrasematch.android.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Bootstrap ViewModel holding the lookup input as a [StateFlow]. */
class MainViewModel : ViewModel() {
    private val _lookupInput = MutableStateFlow("")
    val lookupInput: StateFlow<String> = _lookupInput.asStateFlow()

    fun updateLookupInput(value: String) {
        _lookupInput.value = value
    }
}

@Composable
fun PhraseMatchApp(viewModel: MainViewModel = viewModel()) {
    val lookupInput by viewModel.lookupInput.collectAsStateWithLifecycle()

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            // target SDK 36 draws edge-to-edge, so keep the field clear of the
            // status bar and any cutout before applying the content padding.
            Column(modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                TextField(
                    value = lookupInput,
                    onValueChange = viewModel::updateLookupInput,
                    label = { Text(stringResource(R.string.lookup_input)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("lookup.input"),
                )
            }
        }
    }
}
