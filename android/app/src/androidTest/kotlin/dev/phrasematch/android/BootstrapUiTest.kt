package dev.phrasematch.android

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class BootstrapUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    @Test
    fun launchedMainActivityShowsEditableLookupInputField() {
        val field = rule.onNodeWithTag(LOOKUP_INPUT_TAG)
        field.assertExists()
        field.performTextInput("tighten the screws")
        rule.onNode(hasText("tighten the screws", substring = true)).assertExists()
    }

    @Test
    fun contractFixturesAreReadableFromInstrumentationAssets() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val fixtures = listOf(
            "wire/lookup-request.json",
            "wire/history-page.json",
            "wire/error.json",
            "seed/dirty-laundry.json",
            "seed/tighten-screws.json",
            "fake/make-mountain.json",
        )
        for (path in fixtures) {
            val bytes = assets.open(path).use { input -> input.readBytes() }
            assertTrue("asset $path is empty", bytes.isNotEmpty())
        }
    }

    companion object {
        const val LOOKUP_INPUT_TAG = "lookup.input"
    }
}
