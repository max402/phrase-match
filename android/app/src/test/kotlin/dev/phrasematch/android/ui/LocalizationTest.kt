package dev.phrasematch.android.ui

import dev.phrasematch.android.R
import dev.phrasematch.android.contract.ValidationIssue
import dev.phrasematch.android.lookup.MobileFailure
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * GH-58/12 on the JVM (ticket #86): the code-to-resource mappings and the
 * agreement between the two locale resources.
 *
 * Acceptance criteria:
 * - AC1 — English and Russian contain matching user-facing resource keys:
 *   the two `strings.xml` files hold exactly the same key set;
 * - AC2 — corresponding translations preserve the required formatting
 *   arguments: every key's positional format specifiers (`%1$s`, `%2$d`, …)
 *   are the same multiset in both locales;
 * - AC5 — all known failure categories map to localized resources:
 *   [LocalizedFailure.messageId] is asserted for every [MobileFailure]
 *   variant and every named backend code, and each resource it returns is
 *   present in both locales;
 * - AC6 — all emitted validation codes map to localized resources:
 *   [LocalizedValidation.messageId] is asserted for every code the
 *   validators emit, `payload_too_large` included;
 * - AC7 — unknown codes display a safe localized fallback: an unknown failure
 *   code keeps its variant's generic wording and an unknown validation code
 *   maps to `validation_unknown`, both present in both locales;
 * - AC8 — no raw provider or backend message appears as fallback UI: the
 *   fallback mappings are fixed resources that take no code argument, and
 *   the ticket's indexed-path example converts to a human-readable field
 *   description ("Phrase of German variant 2") whose parts are all
 *   resources — the raw path and code are never arguments;
 * - the ticket's Examples row: `ValidationIssue("targets[0].variants[1].phrase",
 *   "duplicate_variant")` maps to the duplicate message plus a German
 *   variant-2 (one-based) field description.
 */
class LocalizationTest {

    // ---- the two resource files ------------------------------------------------

    private val english = readStrings("values/strings.xml")
    private val russian = readStrings("values-ru/strings.xml")

    private fun readStrings(relativePath: String): Map<String, String> {
        val file = locateResFile(relativePath)
        val documents = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(file)
        val strings = mutableMapOf<String, String>()
        val root = documents.documentElement
        val nodes = root.childNodes
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? Element ?: continue
            val name = element.getAttribute("name")
            assertTrue(
                "duplicate key $name in ${file.path}",
                strings.put(name, element.textContent) == null,
            )
        }
        return strings
    }

    /** Unit tests run in the module directory, but walk up as well so the
     *  suite also passes from a repository-root working directory. */
    private fun locateResFile(relativePath: String): File {
        var directory: File? = File(System.getProperty("user.dir"))
        while (directory != null) {
            val candidate = File(directory, "src/main/res/$relativePath")
            if (candidate.isFile) return candidate
            val nested = File(directory, "android/app/src/main/res/$relativePath")
            if (nested.isFile) return nested
            directory = directory.parentFile
        }
        throw AssertionError("src/main/res/$relativePath not found from ${System.getProperty("user.dir")}")
    }

    /** The positional format specifiers of one string, sorted: `%1$s`,
     *  `%2$d`, … A translation must carry exactly the same set. */
    private fun placeholders(value: String): List<String> {
        val pattern = Regex("%(\\d+\\$)?[a-zA-Z]")
        return pattern.findAll(value).map { it.value }.toList().sorted()
    }

    @Test
    fun englishAndRussianHoldMatchingKeys() {
        // AC1: no key only one locale has — lint's MissingTranslation and
        // ExtraTranslation both fail otherwise, and a missing key would fall
        // back to English mid-sentence in the Russian UI.
        val onlyEnglish = english.keys - russian.keys
        val onlyRussian = russian.keys - english.keys
        assertEquals("keys missing from values-ru: $onlyEnglish", emptySet<String>(), onlyEnglish)
        assertEquals("keys missing from values: $onlyRussian", emptySet<String>(), onlyRussian)
        assertTrue("the default resources are empty", english.isNotEmpty())

        // GH-299: the four restore-offer strings the account section's dialog
        // reads are among those keys in both locales — a key only one locale
        // has, or one neither has, would leave the dialog unworded.
        for (name in listOf(
            "account_restore_title",
            "account_restore_message",
            "account_restore_confirm",
            "account_restore_cancel",
        )) {
            assertNotNull("English resources miss $name", english[name])
            assertNotNull("Russian resources miss $name", russian[name])
        }
    }

    @Test
    fun translationsPreserveFormattingArguments() {
        // AC2: every key's positional arguments survive the translation.
        val mismatches = english.mapNotNull { (key, englishValue) ->
            val russianValue = russian[key] ?: return@mapNotNull "$key missing"
            val expected = placeholders(englishValue)
            val actual = placeholders(russianValue)
            if (expected == actual) null else "$key: $expected vs $actual"
        }
        assertEquals("formatting argument mismatches", emptyList<String>(), mismatches)

        // The indexed field descriptions the ticket names carry both of
        // their arguments in both locales.
        for (key in listOf(
            "validation_field_variant_phrase",
            "validation_field_variant_register",
            "validation_field_variant_closeness",
            "validation_field_variant_example",
            "validation_field_warning_phrase",
            "validation_field_warning_note",
        )) {
            assertEquals("$key English arguments", listOf("%1\$s", "%2\$d"), placeholders(english.getValue(key)))
            assertEquals("$key Russian arguments", listOf("%1\$s", "%2\$d"), placeholders(russian.getValue(key)))
        }
    }

    // ---- AC5: failure categories ------------------------------------------------

    private val deviceFailures = mapOf(
        MobileFailure.InvalidInput to R.string.failure_invalid_input,
        MobileFailure.NotConfigured to R.string.failure_not_configured,
        MobileFailure.Offline to R.string.lookup_offline,
        MobileFailure.Unreachable to R.string.failure_unreachable,
        MobileFailure.Timeout to R.string.failure_timeout,
        MobileFailure.Interrupted to R.string.failure_interrupted,
        MobileFailure.InvalidResponse to R.string.failure_invalid_response,
        MobileFailure.Storage to R.string.failure_storage,
    )

    /** The codes that name a situation more specifically than "answered with
     *  an error". */
    private val specificCodes = mapOf(
        "not_found" to R.string.failure_not_found,
        "busy" to R.string.failure_busy,
        "unsupported_phrase" to R.string.failure_unsupported_phrase,
        "invalid_provider_output" to R.string.failure_invalid_provider_output,
        "provider_timeout" to R.string.failure_provider_timeout,
        "provider_unavailable" to R.string.failure_provider_unavailable,
        "lookup_in_progress" to R.string.failure_lookup_in_progress,
    )

    @Test
    fun everyDeviceClassifiedFailureMapsToItsOwnResource() {
        for ((failure, resource) in deviceFailures) {
            assertEquals("$failure", resource, LocalizedFailure.messageId(failure))
        }
    }

    @Test
    fun everyNamedBackendCodeMapsToItsOwnResource() {
        // Both envelope kinds.
        for ((code, resource) in specificCodes) {
            assertEquals(
                "Generation($code)",
                resource,
                LocalizedFailure.messageId(MobileFailure.Generation(code, retryable = true)),
            )
            assertEquals(
                "Http($code)",
                resource,
                LocalizedFailure.messageId(MobileFailure.Http(code, retryable = true)),
            )
        }
    }

    @Test
    fun remainingAndUnknownCodesKeepTheGenericWordingOfTheirVariant() {
        // AC7/AC8: the rest of the contract vocabulary — and any code this
        // build has never seen — keeps the generic per-variant fallback. The
        // raw code is an argument nowhere: the fallback resources are fixed.
        val remaining = listOf(
            "storage_failure",
            "invalid_request",
            "forbidden_origin",
            "stale_revision",
            "payload_too_large",
            "unsupported_media_type",
            "precondition_required",
            "some_future_code",
            "",
        )
        for (code in remaining) {
            assertEquals(
                "Generation($code)",
                R.string.failure_generation,
                LocalizedFailure.messageId(MobileFailure.Generation(code, retryable = true)),
            )
            assertEquals(
                "Http($code)",
                R.string.failure_http,
                LocalizedFailure.messageId(MobileFailure.Http(code, retryable = true)),
            )
        }

        // Every resource any mapping can return exists in both locales, so a
        // fallback is localized rather than a missing-resource crash.
        val coded = (specificCodes.keys + remaining).flatMap { code ->
            listOf(
                MobileFailure.Generation(code, retryable = true),
                MobileFailure.Http(code, retryable = true),
            )
        }
        assertResourcesExistInBothLocales(
            (deviceFailures.keys + coded).map { LocalizedFailure.messageId(it) }.toSet(),
        )
    }

    // ---- AC6: validation codes ---------------------------------------------------

    @Test
    fun everyEmittedValidationCodeMapsToItsOwnResource() {
        val expected = mapOf(
            "required" to R.string.validation_required,
            "blank" to R.string.validation_blank,
            "control_character" to R.string.validation_control_character,
            "too_long" to R.string.validation_too_long,
            "invalid_language" to R.string.validation_invalid_language,
            "invalid_count" to R.string.validation_invalid_count,
            "invalid_origin" to R.string.validation_invalid_origin,
            "duplicate_variant" to R.string.validation_duplicate_variant,
            "warning_matches_variant" to R.string.validation_warning_matches_variant,
            "source_changed" to R.string.validation_source_changed,
            "structure_changed" to R.string.validation_structure_changed,
            // The editor's own code, which never appears in the semantic
            // validator's vocabulary.
            "payload_too_large" to R.string.validation_payload_too_large,
        )
        for ((code, resource) in expected) {
            assertEquals(
                "code $code",
                resource,
                LocalizedValidation.messageId(ValidationIssue("meaning", code)),
            )
        }
        assertResourcesExistInBothLocales(expected.values.toSet() + R.string.validation_unknown)
    }

    @Test
    fun unknownValidationCodeMapsToTheSafeFallback() {
        // AC7: an unknown code — a future server addition — reads as a
        // localized sentence, never as the code itself.
        assertEquals(
            R.string.validation_unknown,
            LocalizedValidation.messageId(ValidationIssue("meaning", "some_future_code")),
        )
    }

    // ---- AC8 + the ticket's Examples row: indexed paths --------------------------

    @Test
    fun indexedPathBecomesAHumanReadableFieldDescription() {
        // The ticket's example: targets[0].variants[1].phrase with
        // duplicate_variant refers to German variant 2 — one-based — and
        // neither the path nor the code is an argument of the message.
        val issue = ValidationIssue("targets[0].variants[1].phrase", "duplicate_variant")
        assertEquals(R.string.validation_duplicate_variant, LocalizedValidation.messageId(issue))

        val field = LocalizedValidation.fieldDescription(issue)
        assertEquals(R.string.validation_field_variant_phrase, field.resId)
        assertEquals(R.string.validation_language_german, field.languageResId)
        assertEquals(1, field.index) // zero-based; rendered one-based as 2

        // The English target is the other pinned language.
        val englishField = LocalizedValidation.fieldDescription(
            ValidationIssue("targets[1].variants[0].example", "too_long"),
        )
        assertEquals(R.string.validation_field_variant_example, englishField.resId)
        assertEquals(R.string.validation_language_english, englishField.languageResId)
        assertEquals(0, englishField.index)
    }

    @Test
    fun everyEmittedPathShapeParsesToALocalizedField() {
        // Every path the validators emit resolves to a description resource
        // that exists in both locales; none resolves to the path text.
        val paths = listOf(
            "source.phrase" to null,
            "source.language" to null,
            "meaning" to null,
            "targets" to null,
            "targets[0]" to R.string.validation_language_german,
            "targets[0].language" to R.string.validation_language_german,
            "targets[1].language" to R.string.validation_language_english,
            "targets[0].variants" to R.string.validation_language_german,
            "targets[1].warnings" to R.string.validation_language_english,
            "targets[0].variants[1].phrase" to R.string.validation_language_german,
            "targets[0].variants[2].register" to R.string.validation_language_german,
            "targets[1].variants[0].closenessNote" to R.string.validation_language_english,
            "targets[0].warnings[1].phrase" to R.string.validation_language_german,
            "targets[0].warnings[1].note" to R.string.validation_language_german,
            "usageNotes" to null,
            "usageNotes[3]" to null,
            "origin.status" to null,
            "origin.note" to null,
            "variant.phrase" to null,
            "variant.register" to null,
            "variant.closenessNote" to null,
            "variant.example" to null,
            "content" to null,
        )
        val resources = mutableSetOf<Int>()
        for ((path, languageRes) in paths) {
            val field = LocalizedValidation.fieldDescription(ValidationIssue(path, "blank"))
            assertEquals("language of $path", languageRes, field.languageResId)
            resources += field.resId
            if (languageRes != null) resources += languageRes
        }
        assertResourcesExistInBothLocales(resources)

        // The usage-note and origin descriptions carry their indexes.
        assertEquals(
            R.string.validation_field_usage_note,
            LocalizedValidation.fieldDescription(ValidationIssue("usageNotes[3]", "blank")).resId,
        )
        assertEquals(
            3,
            LocalizedValidation.fieldDescription(ValidationIssue("usageNotes[3]", "blank")).index,
        )
    }

    @Test
    fun unparsablePathAndUnknownTargetIndexFallBackToTheGenericField() {
        // AC8: a path this build cannot parse — and a target index with no
        // language name behind it — reads as "This entry", never as the path.
        val unparsable = LocalizedValidation.fieldDescription(
            ValidationIssue("some.new.path[9].field", "blank"),
        )
        assertEquals(R.string.validation_field_generic, unparsable.resId)
        assertNull(unparsable.languageResId)
        assertNull(unparsable.index)

        val unknownTarget = LocalizedValidation.fieldDescription(
            ValidationIssue("targets[7].variants[0].phrase", "blank"),
        )
        assertEquals(R.string.validation_field_generic, unknownTarget.resId)

        // The generic description exists in both locales, so the fallback is
        // localized.
        assertResourcesExistInBothLocales(setOf(R.string.validation_field_generic, R.string.validation_unknown))
    }

    // ---- helpers -------------------------------------------------------------------

    private fun assertResourcesExistInBothLocales(resources: Set<Int>) {
        // R ids are ints; the check that matters is that the *key* behind
        // each id is present in both files, which the key-parity test above
        // already proves for the whole file. Here we assert the specific
        // keys the mappings return are among them, by name.
        val names = resources.map { resourceName(it) }.toSet()
        for (name in names) {
            assertNotNull("English resources miss $name", english[name])
            assertNotNull("Russian resources miss $name", russian[name])
        }
    }

    /** The resource entry name behind an R id, read from the generated R
     *  class's own field names via reflection so the test never hard-codes
     *  an id that no longer matches its name. */
    private fun resourceName(id: Int): String {
        val fields = R.string::class.java.fields
        for (field in fields) {
            if (field.getInt(null) == id) return field.name
        }
        throw AssertionError("no R.string field carries id $id")
    }
}