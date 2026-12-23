package dev.phrasematch.android.onboarding

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phrasematch.android.configuration.TargetVisibility
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** GH-256: the first-launch screen's preselection, its disabled-Continue
 *  rule, and the choice Continue reports. */
@RunWith(AndroidJUnit4::class)
class OnboardingScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun preselectsSourceAndBothTargets() {
        // AC5: the preselected source is selected and both targets start
        // checked.
        composeRule.setContent {
            OnboardingScreen(preselectedSource = "ru", onContinue = { _, _ -> })
        }
        // The preselected source's radio is selected and both checkboxes
        // start checked.
        composeRule.onNodeWithTag("onboarding.source.ru").assertIsSelected()
        composeRule.onNodeWithTag("onboarding.target.german").assert(isChecked())
        composeRule.onNodeWithTag("onboarding.target.english").assert(isChecked())
    }

    /** Matches a checkbox whose toggleable state is On: the checkbox
     *  carries its checked state as [ToggleableState], never as Selected. */
    private fun isChecked(): SemanticsMatcher =
        SemanticsMatcher("toggleable state is On") { node ->
            node.config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On
        }

    @Test
    fun continueDisabledWithoutTarget() {
        // AC6: Continue is disabled once neither target is checked.
        composeRule.setContent {
            OnboardingScreen(preselectedSource = "ru", onContinue = { _, _ -> })
        }
        composeRule.onNodeWithTag("onboarding.continue").assertIsEnabled()

        composeRule.onNodeWithTag("onboarding.target.german").performClick()
        composeRule.onNodeWithTag("onboarding.target.english").performClick()

        composeRule.onNodeWithTag("onboarding.continue").assertIsNotEnabled()
    }

    @Test
    fun tappingATargetLabelTogglesItsCheckbox() {
        composeRule.setContent {
            OnboardingScreen(preselectedSource = "ru", onContinue = { _, _ -> })
        }

        composeRule.onNodeWithText("English").performClick()

        composeRule.onNodeWithTag("onboarding.target.english").assert(!isChecked())
    }

    @Test
    fun continueReportsChosenLanguages() {
        // AC7: both targets check out as BOTH; unchecking English reports
        // GERMAN, and the source is the selected one.
        val reported = mutableListOf<Pair<String, TargetVisibility>>()
        composeRule.setContent {
            OnboardingScreen(
                preselectedSource = "ru",
                onContinue = { source, targets -> reported += source to targets },
            )
        }

        composeRule.onNodeWithTag("onboarding.continue").performClick()
        assertEquals(listOf("ru" to TargetVisibility.BOTH), reported.toList())

        composeRule.onNodeWithTag("onboarding.target.english").performClick()
        composeRule.onNodeWithTag("onboarding.continue").performClick()
        assertEquals(
            listOf("ru" to TargetVisibility.BOTH, "ru" to TargetVisibility.GERMAN),
            reported.toList(),
        )
    }
}