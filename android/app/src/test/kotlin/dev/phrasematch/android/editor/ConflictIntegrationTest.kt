package dev.phrasematch.android.editor

import dev.phrasematch.android.configuration.BackendEndpoint
import dev.phrasematch.android.configuration.BackendSession
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.WireJson
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.OkHttpPhraseMatchClient
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// GH-129: the editor's JVM integration cases — the *actual*
// [CardEditorViewModel] over the *actual* [OkHttpPhraseMatchClient] (built the
// way the application builds it), against a controlled loopback MockWebServer,
// with the harness's counted [FakeEditorStore] and [FakeEditorNetwork] reused
// as the store and connectivity seams. No backend, no emulator: every answer
// the loopback server gives is one the test queued, and every wait is a poll on
// the state the real stack produced.
//
// What this file proves, with request counts on the wire and visible outcomes
// on the state — the ticket's own example is the second case: a 412 whose
// re-read succeeds is exactly one PUT plus one automatic GET, and nothing else:
// - a successful save is one GET and one PUT, and the stored card is adopted
//   and written to the cache;
// - a conflict whose re-read succeeds: the stale PUT earns exactly one
//   automatic GET, the retained draft goes on against the fresh revision only
//   when the writer asks;
// - a conflict whose re-read failed: the revision stays unknown, resubmission
//   is blocked until a read the writer asked for answers;
// - an explicit reload reads without touching the draft and moves the revision
//   the next save carries;
// - a re-read card whose structure changed blocks resubmission until the draft
//   matches it again.

class ConflictIntegrationTest {

    // ---- harness -------------------------------------------------------------

    private class Harness(val server: MockWebServer) {
        val endpoint: BackendEndpoint = BackendEndpoint.parse(server.url("/pm").toString())
        val client = OkHttpPhraseMatchClient(ClientConfiguration(endpoint))
        val store = FakeEditorStore()
        val network = FakeEditorNetwork(connected = true)

        val session: BackendSession = BackendSession(
            id = UUID.randomUUID(),
            endpoint = endpoint,
            client = client,
            store = store,
            scope = CoroutineScope(EmptyCoroutineContext + SupervisorJob() + Dispatchers.Default),
        )

        val viewModel = CardEditorViewModel(session, network)

        /** Every state the flow published, in order, including the initial one. */
        val states = mutableListOf<CardEditState>()
        lateinit var collector: Job

        fun startCollecting() {
            val scope = CoroutineScope(Dispatchers.Default)
            collector = scope.launch { viewModel.state.collect { states += it } }
        }

        val state: CardEditState get() = viewModel.state.value

        /** Open the card and wait for the real GET to land. */
        suspend fun openCard(card: CardEnvelope): CardEnvelope {
            viewModel.open(UUID.fromString(card.id))
            awaitState("the open read to land") { it.phase == CardEditPhase.EDITING }
            return card
        }

        /** Type [draft] into the form. */
        fun type(draft: CardContent) {
            viewModel.updateDraft(draft)
        }

        /** Poll until [predicate] holds for the editor state, or fail naming
         *  the last state seen. */
        suspend fun awaitState(
            what: String,
            timeout: Duration = 30.seconds,
            predicate: (CardEditState) -> Boolean,
        ): CardEditState {
            val deadline = System.nanoTime() + timeout.inWholeNanoseconds
            while (true) {
                val current = viewModel.state.value
                if (predicate(current)) return current
                if (System.nanoTime() >= deadline) {
                    throw AssertionError("timed out after $timeout waiting for $what; last editor state: $current")
                }
                delay(10)
            }
        }

        fun close() {
            viewModel.close()
            session.scope.cancel()
            collector.cancel()
        }
    }

    private fun integrationTest(body: suspend (Harness) -> Unit) {
        val server = MockWebServer()
        server.start()
        Dispatchers.setMain(Dispatchers.Default)
        try {
            runBlocking {
                val harness = Harness(server)
                harness.startCollecting()
                try {
                    withTimeout(90.seconds) { body(harness) }
                } finally {
                    harness.close()
                }
            }
        } finally {
            Dispatchers.resetMain()
            server.shutdown()
        }
    }

    /** Every request the server recorded, oldest first — the operation count
     *  and order this file asserts against. */
    private fun recordedRequests(server: MockWebServer, count: Int): List<RecordedRequest> =
        (0 until count).map {
            server.takeRequest(10, TimeUnit.SECONDS)
                ?: throw AssertionError("no request #${it + 1} reached the server within 10s")
        }

    // ---- responses -------------------------------------------------------------

    /** A card answer: the envelope the production decoder reads, with the one
     *  strong ETag the transport verifies against it. */
    private fun cardResponse(card: CardEnvelope): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(WireJson.encodeCard(card))
        .addHeader("ETag", etagOf(card))

    /** The stale-revision refusal the contract's 412 carries. */
    private fun conflictResponse(): MockResponse = MockResponse()
        .setResponseCode(412)
        .setHeader("Content-Type", "application/json")
        .setBody("""{"code":"stale_revision","message":"the card is now at another revision","retryable":false}""")

    /** A gateway failure with no decodable envelope: a read that answers with
     *  nothing usable. */
    private fun gatewayFailure(): MockResponse = MockResponse()
        .setResponseCode(503)
        .setHeader("Content-Type", "application/json")
        .setBody("<html>the gateway said no</html>")

    // ---- a successful save ------------------------------------------------------

    /** One GET to open and one PUT to save — the wire's whole operation count —
     *  with the saved card adopted, the snapshot written once and no
     *  device-history row: a correction is a second look at the card. */
    @Test
    fun aSuccessfulSaveIsOneGetOnePutAndWritesTheSnapshotOnce() = integrationTest { harness ->
        val server = harness.server
        val opened = editorCard(revision = 3)
        server.enqueue(cardResponse(opened))
        val edit = editedDraft(opened)
        val stored = savedAs(opened, revision = 4, content = edit.copy(meaning = "${edit.meaning} | as stored"))
        server.enqueue(cardResponse(stored))

        harness.openCard(opened)
        assertEquals("the open is one GET", 1, server.requestCount)
        assertEquals("GET", recordedRequests(server, 1).single().method)

        harness.type(edit)
        harness.viewModel.save()
        harness.awaitState("the save to land") { it.phase == CardEditPhase.SAVED }

        val state = harness.state
        assertEquals(CardEditPhase.SAVED, state.phase)
        assertEquals(stored.content, state.draft)
        assertEquals(4L, state.submitRevision)
        assertNull(state.failure)
        assertFalse(harness.viewModel.isDirty)

        assertEquals("the save is one GET and one PUT", 2, server.requestCount)
        // The open's GET is already consumed above; this is the PUT.
        val put = recordedRequests(server, 1)[0]
        assertEquals("PUT", put.method)
        assertEquals("/pm/api/v1/cards/$editorCardId", put.requestUrl?.encodedPath)
        assertEquals("\"3\"", put.getHeader("If-Match"))
        assertEquals(String(WireJson.encodeContent(edit)), put.body.readUtf8())

        assertEquals(listOf(stored), harness.store.upserts)
        assertEquals(stored, harness.store.snapshotOf(editorCardId))
        assertTrue("a correction wrote no device-history row", harness.store.historyRows.isEmpty())
    }

    // ---- the ticket's example: 412 with a successful GET ---------------------------

    /** A stale PUT plus the one automatic re-read the contract earns: after the
     *  412 the server has seen exactly one PUT and one GET, and nothing more —
     *  the retained draft goes out against the fresh revision only when the
     *  writer presses Save again. */
    @Test
    fun aConflictWithASuccessfulRereadIsOnePutPlusOneAutomaticGet() = integrationTest { harness ->
        val server = harness.server
        val opened = editorCard(revision = 3)
        server.enqueue(cardResponse(opened))
        server.enqueue(conflictResponse())
        val current = editorCard(
            revision = 4,
            content = seedContent.copy(meaning = "Someone else rewrote the meaning."),
        )
        server.enqueue(cardResponse(current))

        harness.openCard(opened)
        val edit = editedDraft(opened)
        harness.type(edit)
        harness.viewModel.save()

        // The conflict is announced and the one automatic re-read answers.
        harness.awaitState("the conflict re-read to land") {
            it.phase == CardEditPhase.CONFLICT && it.persistedForReview != null
        }
        val conflicted = harness.state
        assertEquals(current, conflicted.persistedForReview)
        assertEquals(4L, conflicted.submitRevision)
        assertEquals("the conflict lost the writer's draft", edit, conflicted.draft)
        assertTrue(harness.viewModel.canSubmit)

        // One PUT plus one automatic GET: the open, the stale PUT and the read
        // it earned — and the PUT carried the draft's own revision. Nothing
        // resubmits behind the conflict.
        assertEquals("a stale save plus its re-read is three requests", 3, server.requestCount)
        val recorded = recordedRequests(server, 3)
        assertEquals(listOf("GET", "PUT", "GET"), recorded.map { it.method })
        assertEquals("\"3\"", recorded[1].getHeader("If-Match"))
        assertEquals(String(WireJson.encodeContent(edit)), recorded[1].body.readUtf8())

        // The writer's one explicit re-submit: the retained draft against the
        // fresh revision, and the stored card lands.
        val stored = savedAs(current, revision = 5, content = edit)
        server.enqueue(cardResponse(stored))
        harness.viewModel.save()
        harness.awaitState("the re-submit to land") { it.phase == CardEditPhase.SAVED }

        assertEquals(4, server.requestCount)
        // The first three are already consumed above; this is the re-submit.
        val resubmit = recordedRequests(server, 1)[0]
        assertEquals("PUT", resubmit.method)
        assertEquals("\"4\"", resubmit.getHeader("If-Match"))
        assertEquals(String(WireJson.encodeContent(edit)), resubmit.body.readUtf8())
        assertEquals(listOf(stored), harness.store.upserts)
    }

    // ---- a conflict whose re-read failed -------------------------------------------

    /** A failed re-read leaves the current revision unknown: resubmission is
     *  blocked — an explicit Save sends nothing at all — until a read the
     *  writer asked for answers, and that read is what moves the revision the
     *  next save carries. */
    @Test
    fun aConflictWithAFailedRereadBlocksUntilAnExplicitReloadAnswers() = integrationTest { harness ->
        val server = harness.server
        val opened = editorCard(revision = 3)
        server.enqueue(cardResponse(opened))
        server.enqueue(conflictResponse())
        server.enqueue(gatewayFailure())

        harness.openCard(opened)
        val edit = editedDraft(opened)
        harness.type(edit)
        harness.viewModel.save()

        harness.awaitState("the failed re-read to be reported") {
            it.phase == CardEditPhase.CONFLICT && it.failure != null
        }
        val conflicted = harness.state
        assertNull("a failed re-read put a card on review", conflicted.persistedForReview)
        assertEquals("the submission revision moved without a read", 3L, conflicted.submitRevision)
        assertEquals(edit, conflicted.draft)
        assertEquals(MobileFailure.Unreachable, conflicted.failure)
        assertFalse("a blocked conflict offered resubmission", harness.viewModel.canSubmit)
        assertTrue("a failed re-read offered no way to read again", harness.viewModel.canReload)

        // Blocked: an explicit save sends nothing — the count stays at three.
        harness.viewModel.save()
        delay(500)
        assertEquals("a blocked conflict still sent a request", 3, server.requestCount)

        // The way forward is the deliberate re-read; it moves the revision the
        // save carries without touching the draft.
        val current = editorCard(revision = 4, content = seedContent.copy(meaning = "Someone else rewrote the meaning."))
        server.enqueue(cardResponse(current))
        harness.viewModel.reloadCurrent()
        harness.awaitState("the explicit reload to land") { it.phase == CardEditPhase.RELOADED }

        val reloaded = harness.state
        assertEquals(current, reloaded.persistedForReview)
        assertEquals(4L, reloaded.submitRevision)
        assertEquals("the reload touched the draft", edit, reloaded.draft)
        assertNull(reloaded.failure)
        assertTrue(harness.viewModel.canSubmit)

        val stored = savedAs(current, revision = 5, content = edit)
        server.enqueue(cardResponse(stored))
        harness.viewModel.save()
        harness.awaitState("the re-submit to land") { it.phase == CardEditPhase.SAVED }

        assertEquals(5, server.requestCount)
        val recorded = recordedRequests(server, 5)
        assertEquals(listOf("GET", "PUT", "GET", "GET", "PUT"), recorded.map { it.method })
        assertEquals("\"4\"", recorded[4].getHeader("If-Match"))
        assertEquals(String(WireJson.encodeContent(edit)), recorded[4].body.readUtf8())
    }

    // ---- an explicit reload ----------------------------------------------------------

    /** A deliberate reload reads the current card without touching the draft,
     *  and the revision it read is what the next save carries. */
    @Test
    fun anExplicitReloadReadsTheCardWithoutTouchingTheDraft() = integrationTest { harness ->
        val server = harness.server
        val opened = editorCard(revision = 3)
        server.enqueue(cardResponse(opened))
        harness.openCard(opened)
        assertEquals("GET", recordedRequests(server, 1).single().method)

        val edit = editedDraft(opened)
        harness.type(edit)

        val current = editorCard(revision = 5, content = seedContent.copy(meaning = "Someone else's rewrite."))
        server.enqueue(cardResponse(current))
        harness.viewModel.reloadCurrent()
        harness.awaitState("the reload to land") { it.phase == CardEditPhase.RELOADED }

        val reloaded = harness.state
        assertEquals(current, reloaded.persistedForReview)
        assertEquals(5L, reloaded.submitRevision)
        assertEquals("the reload touched the draft", edit, reloaded.draft)
        assertTrue(harness.viewModel.isDirty)
        assertTrue(harness.viewModel.canSubmit)

        assertEquals("the reload is one GET plus the open's GET", 2, server.requestCount)
        // The open's GET is already consumed above; this is the reload's GET.
        val reload = recordedRequests(server, 1)[0]
        assertEquals("GET", reload.method)
        assertEquals("/pm/api/v1/cards/$editorCardId", reload.requestUrl?.encodedPath)

        // The re-submit carries the revision the reload read and the retained
        // draft, exactly.
        val stored = savedAs(current, revision = 6, content = edit)
        server.enqueue(cardResponse(stored))
        harness.viewModel.save()
        harness.awaitState("the re-submit to land") { it.phase == CardEditPhase.SAVED }

        assertEquals(3, server.requestCount)
        // The two GETs are already consumed above; this is the PUT.
        val put = recordedRequests(server, 1)[0]
        assertEquals("PUT", put.method)
        assertEquals("\"5\"", put.getHeader("If-Match"))
        assertEquals(String(WireJson.encodeContent(edit)), put.body.readUtf8())
    }

    // ---- a changed structure on the re-read -------------------------------------------

    /** A re-read card whose warning count diverged from the draft blocks
     *  resubmission and names the divergence, until the writer reproduces the
     *  structure the card holds — then the one re-submit is eligible. */
    @Test
    fun aChangedStructureOnTheRereadBlocksResubmissionUntilTheDraftMatches() = integrationTest { harness ->
        val server = harness.server
        val opened = editorCard(revision = 3)
        server.enqueue(cardResponse(opened))
        server.enqueue(conflictResponse())
        val diverged = withDivergedStructure(editorCard(revision = 4))
        server.enqueue(cardResponse(diverged))

        harness.openCard(opened)
        val edit = editedDraft(opened)
        harness.type(edit)
        harness.viewModel.save()

        harness.awaitState("the conflict re-read to land") {
            it.phase == CardEditPhase.CONFLICT && it.persistedForReview != null
        }
        val conflicted = harness.state
        assertEquals(diverged, conflicted.persistedForReview)
        assertFalse(
            "the structure verdict ignored the diverged card",
            harness.viewModel.structureMatchesPersisted,
        )
        assertTrue(
            "the divergence was not named: ${conflicted.validationErrors}",
            conflicted.validationErrors.any { it.code == "structure_changed" },
        )
        assertFalse(harness.viewModel.canSubmit)

        // Blocked: an explicit save sends nothing, and no read happens on its own.
        harness.viewModel.save()
        delay(500)
        assertEquals("a blocked conflict sent a request", 3, server.requestCount)

        // The writer reproduces the structure the re-read showed: the verdict
        // follows the card on review, and only then is the re-submit eligible.
        val matched = editedDraft(diverged)
        harness.type(matched)
        assertTrue(harness.state.validationErrors.isEmpty())
        assertTrue(harness.viewModel.structureMatchesPersisted)
        assertTrue(harness.viewModel.canSubmit)

        val stored = savedAs(diverged, revision = 5, content = matched)
        server.enqueue(cardResponse(stored))
        harness.viewModel.save()
        harness.awaitState("the re-submit to land") { it.phase == CardEditPhase.SAVED }

        assertEquals(4, server.requestCount)
        val recorded = recordedRequests(server, 4)
        assertEquals(listOf("GET", "PUT", "GET", "PUT"), recorded.map { it.method })
        assertEquals("\"4\"", recorded[3].getHeader("If-Match"))
        assertEquals(String(WireJson.encodeContent(matched)), recorded[3].body.readUtf8())
    }
}