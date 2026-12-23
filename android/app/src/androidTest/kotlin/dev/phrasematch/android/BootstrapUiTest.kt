package dev.phrasematch.android

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
        // A fresh install meets the first-launch onboarding (GH-256) before
        // the lookup field; complete it when it is shown, then the field is
        // there either way.
        clickContinueIfOnboardingIsShown()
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

    /** Completes the first-launch onboarding when the launched activity
     *  shows it, and waits for the lookup screen either way: a fresh
     *  install meets onboarding, an installation that already completed it
     *  goes straight to lookup, and which of the two this is depends only
     *  on what ran before. */
    private fun clickContinueIfOnboardingIsShown() {
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasTestTag(ONBOARDING_CONTINUE_TAG))
                .fetchSemanticsNodes().isNotEmpty() ||
                rule.onAllNodes(hasTestTag(LOOKUP_INPUT_TAG))
                    .fetchSemanticsNodes().isNotEmpty()
        }
        val onboardingShown = rule.onAllNodes(hasTestTag(ONBOARDING_CONTINUE_TAG))
            .fetchSemanticsNodes().isNotEmpty()
        if (onboardingShown) {
            rule.onNodeWithTag(ONBOARDING_CONTINUE_TAG).performClick()
            rule.waitUntil(10_000) {
                rule.onAllNodes(hasTestTag(LOOKUP_INPUT_TAG))
                    .fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    companion object {
        const val LOOKUP_INPUT_TAG = "lookup.input"
        const val ONBOARDING_CONTINUE_TAG = "onboarding.continue"
    }
}
