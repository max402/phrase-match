package dev.phrasematch.android.account

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-257 (issue #257, part of #4): the Settings account section, driven
 * directly through its [AccountUiState] — the component test the ticket names,
 * so the ACs do not need a Google account or a backend.
 *
 * - AC4: with an empty client id — `AccountUiState.configured` false, the
 *   state this build's empty `PM_GOOGLE_SERVER_CLIENT_ID` produces — the
 *   `account.signIn` button is disabled, the section says sign-in is not
 *   configured, and a click reaches nothing.
 * - AC5: with `signedIn` true the section shows `account.signedIn` and no
 *   `account.signIn` node exists at all.
 * - GH-299 AC8: with `restoreOffered` true the section shows
 *   `account.restore.dialog`, and tapping its confirm button calls only
 *   `onRestore` once and its cancel button only `onDecline` once.
 *
 * GH-258 adds the signed-in section's `account.delete` button: it opens the
 * confirmation dialog stating the deletion policy, the confirm button runs
 * the deletion callback once and closes the dialog, and the cancel button
 * closes it having called nothing.
 */
@RunWith(AndroidJUnit4::class)
class AccountSectionTest {

    @get:Rule
    val composeRule = createComposeRule()

    /** AC4: an unconfigured build keeps the button on screen, disabled. */
    @Test
    fun unconfiguredButtonIsDisabled() {
        // The state an empty BuildConfig.PM_GOOGLE_SERVER_CLIENT_ID produces:
        // the default AccountUiState() of a build with no client id.
        val state = AccountUiState()
        assertEquals(
            "the test build carries no Google client id, so the default state is unconfigured",
            false,
            state.configured,
        )

        var clicks = 0
        composeRule.setContent {
            AccountSection(state = state, onSignIn = { clicks += 1 }, onDeleteAccount = { })
        }

        composeRule.onNodeWithTag("account.signIn").assertIsNotEnabled()
        composeRule.onNodeWithTag("account.notConfigured").assertExists()
        composeRule.onNodeWithTag("account.signIn").performClick()
        composeRule.waitForIdle()
        assertEquals("a disabled button reports no sign-in", 0, clicks)
    }

    /** AC5: a signed-in session shows the signed-in text and no button. */
    @Test
    fun signedInHidesTheButton() {
        composeRule.setContent {
            AccountSection(
                state = AccountUiState(signedIn = true, configured = true),
                onSignIn = { },
                onDeleteAccount = { },
            )
        }

        composeRule.onNodeWithTag("account.signedIn").assertExists()
        composeRule.onNodeWithTag("account.signIn").assertDoesNotExist()
    }

    /** GH-299 AC8: the offer opens `account.restore.dialog`, and each of its
     *  two buttons reaches only its own callback. */
    @Test
    fun restoreDialogConfirmAndCancel() {
        var restores = 0
        var declines = 0
        // The offer as the view model publishes it: answering it removes it,
        // exactly as `restoreOffered` turning false closes the dialog.
        val offered = mutableStateOf(true)
        composeRule.setContent {
            AccountSection(
                state = AccountUiState(configured = true, restoreOffered = offered.value),
                onSignIn = { },
                onDeleteAccount = { },
                onRestore = {
                    restores += 1
                    offered.value = false
                },
                onDecline = {
                    declines += 1
                    offered.value = false
                },
            )
        }

        composeRule.onNodeWithTag("account.restore.dialog").assertExists()

        // Cancelling reports a decline only, and the question is gone.
        composeRule.onNodeWithTag("account.restore.cancel").performClick()
        composeRule.waitForIdle()
        assertEquals(1, declines)
        assertEquals("cancelling restores nothing", 0, restores)
        composeRule.onNodeWithTag("account.restore.dialog").assertDoesNotExist()

        // The next offer is answered by the confirmation alone.
        offered.value = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("account.restore.dialog").assertExists()
        composeRule.onNodeWithTag("account.restore.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(1, restores)
        assertEquals("confirming reports no decline", 1, declines)
        composeRule.onNodeWithTag("account.restore.dialog").assertDoesNotExist()
    }

    /** GH-299: with no offer the section shows no dialog at all. */
    @Test
    fun noOfferShowsNoDialog() {
        composeRule.setContent {
            AccountSection(
                state = AccountUiState(configured = true),
                onSignIn = { },
                onDeleteAccount = { },
            )
        }

        composeRule.onNodeWithTag("account.restore.dialog").assertDoesNotExist()
    }

    /** The configured-but-signed-out state the exchange runs from: the button
     *  is enabled and one click reports one sign-in. */
    @Test
    fun configuredSignedOutButtonStartsSignIn() {
        var clicks = 0
        composeRule.setContent {
            AccountSection(
                state = AccountUiState(configured = true),
                onSignIn = { clicks += 1 },
                onDeleteAccount = { },
            )
        }

        composeRule.onNodeWithTag("account.signIn").assertIsEnabled()
        composeRule.onNodeWithTag("account.signIn").performClick()
        assertEquals(1, clicks)
    }

    /** GH-258: a signed-out section has no delete button at all — the action
     *  belongs to the signed-in session. */
    @Test
    fun signedOutSectionHasNoDeleteButton() {
        composeRule.setContent {
            AccountSection(
                state = AccountUiState(configured = true),
                onSignIn = { },
                onDeleteAccount = { },
            )
        }

        composeRule.onNodeWithTag("account.delete").assertDoesNotExist()
    }

    /** GH-258: the signed-in `account.delete` button opens the confirmation
     *  dialog, whose message states the 30-day policy; confirming runs the
     *  callback once and closes the dialog, and cancelling closes it having
     *  called nothing. */
    @Test
    fun deleteConfirmationRunsTheDeletionOnce() {
        var deletions = 0
        composeRule.setContent {
            AccountSection(
                state = AccountUiState(signedIn = true, configured = true),
                onSignIn = { },
                onDeleteAccount = { deletions += 1 },
            )
        }

        // The dialog does not exist before the button is pressed: a click on
        // the button is the only thing that opens it.
        composeRule.onNodeWithTag("account.deleteMessage").assertDoesNotExist()
        composeRule.onNodeWithTag("account.delete").performClick()
        composeRule.onNodeWithTag("account.deleteMessage").assertExists()
        composeRule.onNodeWithTag("account.deleteMessage").assertTextEquals(
            "Your account will be deleted. It can be recovered for 30 days, then it is removed permanently.",
        )

        // Cancelling calls nothing and closes the dialog.
        composeRule.onNodeWithTag("account.delete.cancel").performClick()
        composeRule.waitForIdle()
        assertEquals("cancelling the confirmation deletes nothing", 0, deletions)
        composeRule.onNodeWithTag("account.deleteMessage").assertDoesNotExist()

        // Opening it again and confirming runs the deletion exactly once.
        composeRule.onNodeWithTag("account.delete").performClick()
        composeRule.onNodeWithTag("account.delete.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals("one confirmation runs one deletion", 1, deletions)
        composeRule.onNodeWithTag("account.deleteMessage").assertDoesNotExist()
    }
}
