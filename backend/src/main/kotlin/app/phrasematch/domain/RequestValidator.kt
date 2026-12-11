package app.phrasematch.domain

/**
 * Checks a `POST /lookups` body and derives its canonical key, before any
 * stream starts or database is touched (§4, §5 step 1). The language fields
 * arrive as contract enums, so unknown labels are already parse failures;
 * what is left — and what must not slip through to the provider — is:
 *
 * - phrase length in **Unicode code points**: §4 counts "160 Unicode
 *   characters", and a phrase of 160 characters outside the basic plane is
 *   valid even though its UTF-16 representation is longer;
 * - no control characters in the submitted phrase (single-line input, §3 —
 *   U+0085 NEL normalizes away as whitespace but is still rejected, per the
 *   rule that the two checks stay separate);
 * - text that is not whitespace-only after normalization (it could not key a
 *   card);
 * - targets exactly `["de", "en"]`, in order.
 */
object RequestValidator {
    /** §4: input above 160 Unicode characters is invalid. */
    const val MAX_PHRASE_CODE_POINTS: Int = 160

    sealed interface Result {
        /** A checked request and the [LookupKey] it resolves to. */
        data class Valid(val request: LookupRequest, val key: LookupKey) : Result

        /** One message per violated rule, in the order above. */
        data class Invalid(val violations: List<String>) : Result
    }

    fun validate(request: LookupRequest): Result {
        val violations = mutableListOf<String>()
        val phrase = request.phrase
        val length = PhraseNormalization.codePointLength(phrase)

        if (length == 0) {
            violations += "phrase: must contain 1-$MAX_PHRASE_CODE_POINTS characters"
        } else {
            if (length > MAX_PHRASE_CODE_POINTS) {
                violations += "phrase: contains $length characters, above the $MAX_PHRASE_CODE_POINTS limit"
            }
            if (PhraseNormalization.hasControlCharacter(phrase)) {
                violations += "phrase: contains control characters"
            } else if (PhraseNormalization.normalize(phrase).isEmpty()) {
                violations += "phrase: empty after normalization"
            }
        }

        if (request.targetLanguages != listOf(TargetLanguage.DE, TargetLanguage.EN)) {
            violations += "targetLanguages: must be de, en in that order"
        }

        return if (violations.isEmpty()) {
            Result.Valid(request, LookupKey.of(request.sourceLanguage, phrase))
        } else {
            Result.Invalid(violations.toList())
        }
    }
}
