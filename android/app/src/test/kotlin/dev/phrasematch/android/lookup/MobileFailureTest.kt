package dev.phrasematch.android.lookup

import dev.phrasematch.android.contract.ApiError
import dev.phrasematch.android.network.ClientFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Field
import java.lang.reflect.Modifier

// The mapping layer alone: which situation each answer is, and whether the user
// gets an explicit retry for it (ADR 0001, "Failure codes and retryability").
//
// Three claims are checked here, and only these:
//
// - A failure this device classified gets its own variant and a fixed flag, and
//   the shared vectors' `failureCode` for it is null — there is no server envelope
//   behind an interrupted lookup or an offline verdict to report a code from.
// - A verdict the backend reported travels unchanged: [FailureMapper] forwards the
//   code and the flag it was given, for every code the contract declares and in
//   both flag directions, because the contract leaves `retryable` to the response
//   and only the backend knows whether trying again is a real option.
// - Neither type carries display text of its own. That last claim is about the
//   *types*, so it is checked against the compiled class files: every instance
//   field of every variant is named against the list the design allows, every
//   accessor a screen could call is named, and the scan is pinned to the variant
//   list the seal declares so it cannot pass by having looked at nothing.

/** The `lookup_error` codes `contract/wire-schemas.mjs` declares. */
private val LOOKUP_ERROR_CODES = listOf(
    "unsupported_phrase",
    "invalid_provider_output",
    "lookup_in_progress",
    "busy",
    "provider_timeout",
    "provider_unavailable",
    "storage_failure",
)

/** The HTTP envelope codes `contract/wire-schemas.mjs` declares. */
private val ENVELOPE_ERROR_CODES = listOf(
    "invalid_request",
    "forbidden_origin",
    "not_found",
    "stale_revision",
    "payload_too_large",
    "unsupported_media_type",
    "precondition_required",
    "busy",
    "storage_failure",
)

/** A message as a backend might have written it, which no mapping may carry
 *  onward: a refusal echoes the submitted phrase straight into its own message. */
private const val SERVER_MESSAGE = "No seed entry matches «делать из МУХИ слона» in ru→de."

/** One client-classified failure, with the flag and code the vectors read it as. */
private class Retryability(
    val failure: MobileFailure,
    val case: String,
    val retryable: Boolean,
)

private fun clientClassifiedCases(): List<Retryability> = listOf(
    Retryability(MobileFailure.InvalidInput, "invalidInput", false),
    Retryability(MobileFailure.NotConfigured, "notConfigured", false),
    Retryability(MobileFailure.Offline, "offline", true),
    Retryability(MobileFailure.Unreachable, "unreachable", true),
    Retryability(MobileFailure.Timeout, "timeout", true),
    Retryability(MobileFailure.Interrupted, "interrupted", true),
    Retryability(MobileFailure.InvalidResponse, "invalidResponse", false),
    Retryability(MobileFailure.Storage, "storage", true),
)

/** The flags this client's own cases carry, and the same cases a log may name. */
private val CLIENT_LOG_TOKENS = mapOf(
    MobileFailure.InvalidInput to " failure=invalidInput",
    MobileFailure.NotConfigured to " failure=notConfigured",
    MobileFailure.Offline to " failure=offline",
    MobileFailure.Unreachable to " failure=unreachable",
    MobileFailure.Timeout to " failure=timeout",
    MobileFailure.Interrupted to " failure=interrupted",
    MobileFailure.InvalidResponse to " failure=invalidResponse",
    MobileFailure.Storage to " failure=storage",
)

/** Every field a JVM consumer can see on [type] that belongs to an instance: a
 *  singleton holder is the class's own bookkeeping, not part of what a screen
 *  reads out of a value. */
private fun instanceFields(type: Class<*>): List<Field> =
    type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }

/** The concrete variants of a sealed type, as the compiled class files declare
 *  them: Kotlin nests them, so a variant added to the seal shows up here whether
 *  or not anything else noticed. */
private fun variantNames(base: Class<*>): Set<String> = base.classes
    .filter { base.isAssignableFrom(it) && !it.isInterface }
    .map { it.simpleName }
    .toSet()

/** The names of this package's sealed variants, in the form `Class.forName`
 *  wants: `MobileFailure.Offline` is the class file `MobileFailure$Offline`. */
private fun variantClassName(outer: String, nested: String) =
    "dev.phrasematch.android.lookup." + outer + "$" + nested

class MobileFailureTest {

    // ---- the flags, and the null code beside them ---------------------------

    /** A failure this device classified has no server envelope behind it, so the
     *  vectors read it as `failureCode: null` with a flag fixed per case: the
     *  transport's own outcomes and an offline verdict are retryable, because the
     *  user may resubmit and nothing resubmits by itself, while a refusal this
     *  device reached without asking the backend is not, because the same text or
     *  the same settings reach the same refusal. */
    @Test
    fun clientClassifiedFailuresHaveFixedFlagsAndNoServerCode() {
        for (case in clientClassifiedCases()) {
            assertEquals("${case.case} is not retryable", case.retryable, case.failure.retryable)
            assertNull(
                "${case.case} reported a server code, but nothing on the wire answered it",
                case.failure.scenarioCode,
            )
        }
        assertEquals(
            "the table named a different set of cases than the seal's own client-classified variants",
            clientClassifiedCases().map { it.failure::class.java.simpleName }.toSet(),
            variantNames(MobileFailure::class.java) - setOf("Generation", "Http"),
        )
    }

    /** A verdict the backend reported stays itself in both fields: the code it
     *  chose and the flag it set, including a flag this layer would have guessed
     *  the other way round. Forwarding is the whole job — a client-invented flag
     *  would contradict the backend's own answer about its provider, and an
     *  invented code would invent a situation the backend never named. */
    @Test
    fun serverVerdictsKeepTheirOwnCodeAndTheirOwnFlag() {
        for (code in LOOKUP_ERROR_CODES + ENVELOPE_ERROR_CODES + listOf("a_code_this_contract_does_not_declare")) {
            for (flag in listOf(true, false)) {
                val generation = MobileFailure.Generation(code, flag)
                assertEquals("generation $code lost the server's flag", flag, generation.retryable)
                assertEquals("generation $code lost the server's code", code, generation.scenarioCode)

                val http = MobileFailure.Http(code, flag)
                assertEquals("http $code lost the server's flag", flag, http.retryable)
                assertEquals("http $code lost the server's code", code, http.scenarioCode)
            }
        }
    }

    // ---- the mapping, over the whole transport surface ----------------------

    /** One submission per variant of the transport's sealed failure surface, so a
     *  variant the mapper forgot fails here instead of on a screen. The table's
     *  coverage is compared against the variants the compiled seal declares, so
     *  widening `ClientFailure` without widening this table is a failure and not a
     *  silent gap. */
    @Test
    fun failureMapperAnswersEveryVariantOfTheTransportSeal() {
        val table = listOf(
            ClientFailure.Disconnected to MobileFailure.Interrupted,
            ClientFailure.Unreachable to MobileFailure.Unreachable,
            ClientFailure.Timeout to MobileFailure.Timeout,
            ClientFailure.Interrupted to MobileFailure.Interrupted,
            ClientFailure.InvalidResponse to MobileFailure.InvalidResponse,
            // A `412` precondition answers a card save, not a lookup: the lookup
            // stream's seal never produces it, and a save-path failure that
            // reached a lookup says nothing about this submission, which is what
            // `InvalidResponse` means.
            ClientFailure.Conflict to MobileFailure.InvalidResponse,
            ClientFailure.Http(503, ApiError("busy", SERVER_MESSAGE, true)) to MobileFailure.Http("busy", true),
            ClientFailure.Http(500, ApiError("storage_failure", SERVER_MESSAGE, true)) to MobileFailure.Http("storage_failure", true),
            ClientFailure.Http(401, ApiError("unauthorized", SERVER_MESSAGE, false)) to MobileFailure.Http("unauthorized", false),
            ClientFailure.Http(409, ApiError("stale_revision", SERVER_MESSAGE, false)) to MobileFailure.Http("stale_revision", false),
        )

        for ((transport, wanted) in table) {
            val mapped = FailureMapper.from(transport)
            assertEquals("$transport mapped to $mapped", wanted, mapped)
            assertEquals("the flag a transport failure produced disagrees with itself", wanted.retryable, mapped.retryable)
        }

        val declared = variantNames(ClientFailure::class.java)
        val covered = table.map { it.first::class.java.simpleName }.toSet()
        assertEquals("the table skipped a variant of the transport seal", declared, covered)
        assertTrue("the table covered no variant at all: $declared", declared.isNotEmpty())
    }

    /** `retryable` is a field of the envelope, not a property of a code: the same
     *  code arrives retryable or not depending on who answered and why, so the flag
     *  is read from the envelope for every code the contract declares, in both
     *  directions, instead of looked up in a client-side table. */
    @Test
    fun aLookupErrorFrameBecomesTheServersOwnVerbatimVerdict() {
        for (code in LOOKUP_ERROR_CODES) {
            for (flag in listOf(true, false)) {
                val failure = FailureMapper.fromLookupError(ApiError(code, SERVER_MESSAGE, flag))
                assertEquals("$code lost the server's verdict", MobileFailure.Generation(code, flag), failure)
                assertEquals("$code lost its own code", code, failure.scenarioCode)
                assertEquals("$code lost the server's flag", flag, failure.retryable)
            }
        }
    }

    /** A non-success status whose body this contract recognizes is the server's
     *  verdict on the request whatever the status was: a `429 busy` and a `503
     *  busy` say the same thing about the user's next attempt, and the status adds
     *  nothing the envelope did not already say. */
    @Test
    fun anEnvelopeOnAStatusBecomesTheServersOwnVerdict() {
        for (code in ENVELOPE_ERROR_CODES) {
            for (flag in listOf(true, false)) {
                val failure = FailureMapper.from(ClientFailure.Http(429, ApiError(code, SERVER_MESSAGE, flag)))
                assertEquals("$code lost the server's verdict", MobileFailure.Http(code, flag), failure)
                assertEquals("$code lost its own code", code, failure.scenarioCode)
                assertEquals("$code lost the server's flag", flag, failure.retryable)
            }
        }
    }

    /** A status with no recognizable envelope behind it answers only *how* nothing
     *  answered, and that is all the screen gets from it: a server error or a
     *  gateway timeout is worth trying again, and a status this contract has no
     *  reading for is reported as an answer the client could not understand rather
     *  than guessed at. A redirect, an empty body and a body that is not an
     *  envelope all arrive as `Http(status, null)` and all mean the same thing to
     *  this screen. */
    @Test
    fun aStatusWithNoEnvelopeIsJudgedOnTheStatusAlone() {
        for (status in listOf(408, 504)) {
            val mapped = FailureMapper.from(ClientFailure.Http(status, null))
            assertEquals("a gateway timeout is not a timeout", MobileFailure.Timeout, mapped)
            assertTrue("HTTP $status with no envelope refused a retry", mapped.retryable)
        }
        for (status in listOf(500, 502, 503)) {
            val mapped = FailureMapper.from(ClientFailure.Http(status, null))
            assertEquals("HTTP $status with no envelope is not an answer about this phrase", MobileFailure.Unreachable, mapped)
            assertTrue("HTTP $status with no envelope refused a retry", mapped.retryable)
        }
        for (status in listOf(200, 204, 301, 302, 400, 401, 403, 404, 409, 412, 422, 429, 451)) {
            val mapped = FailureMapper.from(ClientFailure.Http(status, null))
            assertEquals("HTTP $status with nothing behind it says more than it can", MobileFailure.InvalidResponse, mapped)
            assertFalse("HTTP $status with nothing behind it offered a retry", mapped.retryable)
        }

        // An envelope outranks the status, because the envelope is the only thing on
        // the wire that names a situation rather than a transport outcome.
        assertEquals(
            "a status carrying an envelope of its own was judged on the status",
            MobileFailure.Http("busy", true),
            FailureMapper.from(ClientFailure.Http(503, ApiError("busy", SERVER_MESSAGE, true))),
        )
    }

    // ---- the types themselves carry no words --------------------------------

    /** "These types hold no user-facing text" is a claim about the compiled
     *  variants, so it is checked against them: every instance field of every
     *  variant is named against the list the design allows, no field a screen reads
     *  is a piece of text, and no accessor a screen could call returns text — a
     *  variant that added a `message`, a `reason`, a `userText` or a string
     *  resource id would fail here.
     *
     *  The scan names the field lists it expects and the variant list the seal
     *  declares, so a variant invisible to it — a wrong class, an empty scan — is a
     *  failure rather than a pass. */
    @Test
    fun theFailureAndStateTypesDeclareNoTextOfTheirOwn() {
        val expected = mapOf(
            "MobileFailure" to mapOf(
                "InvalidInput" to emptySet(),
                "NotConfigured" to emptySet(),
                "Offline" to emptySet(),
                "Unreachable" to emptySet(),
                "Timeout" to emptySet(),
                "Interrupted" to emptySet(),
                "InvalidResponse" to emptySet(),
                "Storage" to emptySet(),
                // A server code is a machine-readable identifier the screen reads in
                // order to say something in its own words: it is not that text.
                "Generation" to setOf("code", "retryable"),
                "Http" to setOf("code", "retryable"),
            ),
            "LookupState" to mapOf(
                "Idle" to emptySet(),
                "Submitting" to emptySet(),
                "Provisional" to setOf("preview"),
                "Complete" to setOf("result"),
                "Failed" to setOf("failure"),
            ),
        )

        var scanned = 0
        for ((outer, variants) in expected) {
            assertEquals(
                "the compiled $outer has variants this scan did not name",
                variantNames(Class.forName("dev.phrasematch.android.lookup.$outer")),
                variants.keys.toSet(),
            )
            assertTrue("$outer declares no variants at all", variants.isNotEmpty())

            for ((nested, allowed) in variants) {
                val type = Class.forName(variantClassName(outer, nested))
                val fields = instanceFields(type)
                assertEquals(
                    "$outer.$nested declares fields this design does not: ${fields.map { it.name }}",
                    allowed,
                    fields.map { it.name }.toSet(),
                )
                val textFieldNames = fields.filter { CharSequence::class.java.isAssignableFrom(it.type) }.map { it.name }
                assertTrue("$outer.$nested holds text in $textFieldNames", textFieldNames.all { it == "code" })

                val accessorsReturningText = type.declaredMethods
                    .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }
                    .filter { CharSequence::class.java.isAssignableFrom(it.returnType) }
                    .map { it.name }
                    // `toString` is the debugging form, `getCode` is the server's
                    // machine-readable identifier, and a data class's `componentN`
                    // merely destructures the fields the assertion above already
                    // pinned. Anything else that hands back text is display text.
                    .filterNot { it == "toString" || it == "getCode" || it.startsWith("component") }
                assertTrue("$outer.$nested returns text from $accessorsReturningText", accessorsReturningText.isEmpty())
                scanned += 1
            }
        }

        assertEquals("the scan did not look at every variant it named", expected.values.sumOf { it.size }, scanned)
    }

    /** The screen's own shape, same rule: the only text it holds is the phrase it
     *  is showing, which is the user's own input, and both halves that carry a
     *  verdict are typed. A failure message, a preview string or a label could not
     *  be added to it without naming itself here. */
    @Test
    fun theScreenStateHoldsOnlyThePhraseAsText() {
        val fields = instanceFields(LookupScreenState::class.java).associateBy { it.name }
        assertEquals(
            "the screen state declares a field this design does not: ${fields.keys}",
            setOf("phrase", "lookup", "cachedCard", "failure", "isRefreshing"),
            fields.keys.toSet(),
        )
        assertEquals(
            "the screen state holds text beyond the phrase the user typed",
            setOf("phrase"),
            fields.values.filter { CharSequence::class.java.isAssignableFrom(it.type) }.map { it.name }.toSet(),
        )
        assertEquals("the delivery half is not typed as a lookup state", LookupState::class.java, fields["lookup"]?.type)
        assertEquals("the failure half is not typed as a failure", MobileFailure::class.java, fields["failure"]?.type)
        assertEquals("the progress half is not a flag", java.lang.Boolean.TYPE, fields["isRefreshing"]?.type)
    }

    /** A transition may be named in a log without quoting the backend: the failure
     *  part of a line is this client's own case name, or the fixed `generation` /
     *  `http` token with the server's flag. A server's code and message are
     *  unrestricted fields off the wire — a refusal can echo the very phrase being
     *  looked up into its message, and a proxy could put anything into a code — so
     *  neither reaches the log. A screen that needs the code reads it from
     *  [MobileFailure], never from the line. */
    @Test
    fun aFailureNamesItselfInALogWithoutAnyServerText() {
        for ((failure, token) in CLIENT_LOG_TOKENS) {
            assertEquals("$failure logged itself as $token", token, failure.logToken)
        }

        val serverTokens = (LOOKUP_ERROR_CODES.flatMap { code -> listOf(true, false).map { code to it } }
            .map { (code, flag) -> MobileFailure.Generation(code, flag).logToken }) +
            ENVELOPE_ERROR_CODES.flatMap { code ->
                listOf(true, false).map { flag -> MobileFailure.Http(code, flag).logToken }
            }
        assertEquals(
            "the server verdicts logged fewer tokens than their codes and flags add up to",
            (LOOKUP_ERROR_CODES.size + ENVELOPE_ERROR_CODES.size) * 2,
            serverTokens.size,
        )

        for (token in CLIENT_LOG_TOKENS.values + serverTokens) {
            assertTrue("a log token does not name its own case: $token", token.startsWith(" failure="))
            assertFalse("the phrase the user typed reached a log token: $token", token.contains("МУХИ"))
            assertFalse("a server message reached a log token: $token", token.contains(SERVER_MESSAGE))
            assertFalse(
                "a server code reached a log token: $token",
                (LOOKUP_ERROR_CODES + ENVELOPE_ERROR_CODES).any { code -> token.contains(code) },
            )
        }

        for (code in LOOKUP_ERROR_CODES) {
            for (flag in listOf(true, false)) {
                assertEquals(
                    "a generation verdict logged away the server's flag",
                    " failure=generation retryable=$flag",
                    MobileFailure.Generation(code, flag).logToken,
                )
            }
        }
        for (code in ENVELOPE_ERROR_CODES) {
            for (flag in listOf(true, false)) {
                assertEquals(
                    "an envelope verdict logged away the server's flag",
                    " failure=http retryable=$flag",
                    MobileFailure.Http(code, flag).logToken,
                )
            }
        }
    }

    /** What a screen is allowed to conclude from a failure, which is exactly one
     *  thing: whether an explicit retry is on the table. A refusal the device
     *  reached before any request exists is noise to retry — the same text is
     *  refused again, and a submission with nowhere to go goes nowhere again —
     *  while a verdict that depends on a network, a provider or a disk that may
     *  simply behave is worth asking for once more. */
    @Test
    fun aFailureSaysOnlyWhetherAnExplicitRetryIsOnTheTable() {
        assertFalse("the same bad text would be refused again, so a retry is noise", MobileFailure.InvalidInput.retryable)
        assertFalse("a submission with nowhere to go would go nowhere again", MobileFailure.NotConfigured.retryable)
        assertTrue("a submission refused for a network that may come back is worth another try", MobileFailure.Offline.retryable)
        assertTrue("a card that arrived but did not save may simply save next time", MobileFailure.Storage.retryable)

        // Nothing else about a failure is a decision this type may make: it names no
        // delay, no attempt count and no action, so `LookupViewModel.retry` and the
        // screen are the only things that can act on it.
        val decisionMethods = MobileFailure::class.java.declaredMethods
            .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }
            .map { it.name }
            .filterNot { it == "getRetryable" || it == "getCode" || it == "toString" || it == "hashCode" || it == "equals" }
        assertTrue("a failure offers more than its flag and its code: $decisionMethods", decisionMethods.isEmpty())
        assertTrue(
            "a failure exposes no member beyond its flag",
            MobileFailure::class.java.declaredMethods.none { !Modifier.isStatic(it.modifiers) && !it.isSynthetic && it.returnType != java.lang.Boolean.TYPE },
        )
    }
}
