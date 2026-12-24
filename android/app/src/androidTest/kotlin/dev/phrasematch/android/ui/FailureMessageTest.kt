package dev.phrasematch.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phrasematch.android.lookup.MobileFailure
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-252 on device: the failure surface says "the server is busy" only when
 * the backend's own code is `busy`, and keeps the generic wording for every
 * other server code.
 *
 * Acceptance criteria:
 * - AC1 — MobileFailure.Generation("busy", true) renders the failure_busy
 *   text with a `lookup.retry` button whose press invokes the callback;
 * - AC2 — MobileFailure.Http("busy", true) renders the failure_busy text;
 * - AC3 — MobileFailure.Http("storage_failure", true) keeps the
 *   failure_http text.
 */
@RunWith(AndroidJUnit4::class)
class FailureMessageTest {

    @get:Rule
    val rule = createComposeRule()

    // The exact resource values of strings.xml, as rendered.
    private val busyText = "The server is busy with other lookups. Try again shortly."
    private val httpText = "The backend answered the request with an error."
    private val generationText = "The backend could not complete this lookup."

    private fun show(failure: MobileFailure, onRetry: (() -> Unit)? = null) {
        rule.setContent {
            MaterialTheme {
                FailureMessage(failure = failure, onRetry = onRetry)
            }
        }
    }

    // ---- AC1: a busy generation gets the busy text and a retry --------------

    @Test
    fun generationBusyShowsBusyTextWithRetry() {
        var retries = 0
        show(MobileFailure.Generation(code = "busy", retryable = true), onRetry = { retries++ })

        rule.onNodeWithTag("failure.message").assertExists().assertTextEquals(busyText)

        // The retryable failure with a caller callback offers the retry
        // button, and pressing it invokes the callback exactly once.
        rule.onNodeWithTag("lookup.retry").assertExists()
        assertEquals(0, retries)
        rule.onNodeWithTag("lookup.retry").performClick()
        assertEquals(1, retries)
    }

    // ---- AC2: a busy HTTP failure gets the busy text -------------------------

    @Test
    fun httpBusyShowsBusyText() {
        show(MobileFailure.Http(code = "busy", retryable = true))

        rule.onNodeWithTag("failure.message").assertExists().assertTextEquals(busyText)    }

    // ---- AC3: every other code keeps its current text ------------------------

    @Test
    fun otherCodeKeepsGenericText() {
        show(MobileFailure.Http(code = "storage_failure", retryable = true))

        rule.onNodeWithTag("failure.message").assertExists().assertTextEquals(httpText)    }

    @Test
    fun otherGenerationCodeKeepsGenericText() {
        // The control from the other side: a code outside the named ones —
        // and any unknown code — keeps the generic generation text, with the
        // raw code itself nowhere on screen (ticket #86 AC7/AC8).
        show(MobileFailure.Generation(code = "storage_failure", retryable = true))

        rule.onNodeWithTag("failure.message").assertExists().assertTextEquals(generationText)
    }

    @Test
    fun unknownCodeKeepsGenericText() {
        // A code this build has never seen falls back the same way.
        show(MobileFailure.Http(code = "some_future_code", retryable = false))

        rule.onNodeWithTag("failure.message").assertExists().assertTextEquals(httpText)
    }

    // Ticket #86 AC5: the codes that name a situation more specifically than
    // "answered with an error" say so, and the backend's own words stay off
    // the screen.

    @Test
    fun httpNotFoundGetsItsOwnText() {
        show(MobileFailure.Http(code = "not_found", retryable = false))
        rule.onNodeWithTag("failure.message")
            .assertTextEquals("The backend could not find what was asked for.")
    }

    @Test
    fun generationUnsupportedPhraseGetsItsOwnText() {
        show(MobileFailure.Generation(code = "unsupported_phrase", retryable = false))
        rule.onNodeWithTag("failure.message")
            .assertTextEquals("This phrase is not supported by the backend.")
    }

    @Test
    fun generationProviderTimeoutGetsItsOwnText() {
        show(MobileFailure.Generation(code = "provider_timeout", retryable = true))
        rule.onNodeWithTag("failure.message")
            .assertTextEquals("The language provider ran out of time. Trying again may work.")
    }
}