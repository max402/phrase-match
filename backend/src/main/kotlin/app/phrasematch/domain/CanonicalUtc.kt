package app.phrasematch.domain

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale

/**
 * The one timestamp form PhraseMatch puts on the wire and accepts from it: an
 * instant in UTC written in RFC 3339 canonical form — uppercase `T`, a literal
 * uppercase `Z`, seconds always present, and optional fractional seconds of 1
 * to 9 digits (trailing zeros are not written, and a lone `.` is not a
 * fraction).
 *
 * The form is pinned deliberately (poc-plan §3-§4, contract `utcDateTime`): a
 * numeric offset is rejected even when it denotes UTC (`+00:00` included),
 * lowercase `t`/`z` is rejected, and calendar-impossible dates are rejected,
 * so stored and wire times stay unambiguous and text-comparable.
 * `DateTimeFormatter` composed field-by-field with `STRICT` resolution and
 * literal `T`/`Z` markers enforces exactly that; `CardValidationTest` pins
 * the accept/reject list against the same cases the contract tests use.
 *
 * The fraction ceiling is the contract's own — `utcDateTime` carries
 * `[0-9]{1,9}` — and it is chosen, not incidental: nine digits is nanosecond
 * precision, which is the finest reading an [Instant] can hold. A finer
 * fraction than that ([MAX_FRACTION_DIGITS] plus one digit or more) is rejected
 * rather than rounded or truncated, because the shorter instant the JVM would
 * have to invent is a different instant than the one submitted, and a value the
 * schema rejects must not be accepted here either. A fraction *within* the limit
 * is accepted exactly as written, and only the digits that carry value are
 * written back out (`.500000000` prints as `.5`).
 */
object CanonicalUtc {
    /** The contract's fraction limit, in digits: nanoseconds, nothing finer. */
    private const val MAX_FRACTION_DIGITS: Int = 9

    /** The dot and the digits that follow it, if the text has a fraction at all. */
    private val FRACTION = Regex("\\.([0-9]+)")

    private fun builder(minimumFractionDigits: Int) =
        DateTimeFormatterBuilder()
            .appendValue(ChronoField.YEAR, 4)
            .appendLiteral('-')
            .appendValue(ChronoField.MONTH_OF_YEAR, 2)
            .appendLiteral('-')
            .appendValue(ChronoField.DAY_OF_MONTH, 2)
            .appendLiteral('T')
            .appendValue(ChronoField.HOUR_OF_DAY, 2)
            .appendLiteral(':')
            .appendValue(ChronoField.MINUTE_OF_HOUR, 2)
            .appendLiteral(':')
            .appendValue(ChronoField.SECOND_OF_MINUTE, 2)
            .optionalStart()
            // Minimum 0: a whole-second instant prints no fraction at all.
            // Minimum 1 for parsing: a lone `.` without digits is not a fraction.
            // Maximum is the contract's [MAX_FRACTION_DIGITS], never a wider value.
            .appendFraction(ChronoField.NANO_OF_SECOND, minimumFractionDigits, MAX_FRACTION_DIGITS, true)
            .optionalEnd()
            .appendLiteral('Z')
            .toFormatter(Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT)

    private val FORMATTER: DateTimeFormatter = builder(0)
    private val PARSER: DateTimeFormatter = builder(1)

    /** Renders [instant] in the canonical form; never emits a lowercase letter or an offset. */
    fun format(instant: Instant): String = FORMATTER.format(instant.atZone(ZoneOffset.UTC))

    /**
     * Parses only the canonical form. A numeric offset, a lowercase `t` or `z`,
     * a missing separator, missing seconds, a dot without digits, a fraction
     * finer than [MAX_FRACTION_DIGITS] digits, or a calendar-impossible date
     * raises a [DateTimeException] — a [DateTimeParseException] when the text
     * does not match the shape — never a silently adjusted instant.
     */
    fun parse(text: String): Instant {
        // Checked here rather than left to the formatter: `appendFraction` consumes
        // digits greedily and only `STRICT` resolution notices a run wider than the
        // declared maximum, so the contract's limit is stated in this code instead
        // of inferred from a JDK width rule.
        val digits = FRACTION.find(text)?.groupValues?.get(1)
        if (digits != null && digits.length > MAX_FRACTION_DIGITS) {
            throw DateTimeParseException(
                "fractional seconds are limited to $MAX_FRACTION_DIGITS digits (nanoseconds), got ${digits.length}: $text",
                text,
                text.indexOf('.'),
            )
        }
        return try {
            LocalDateTime.from(PARSER.parse(text)).toInstant(ZoneOffset.UTC)
        } catch (failure: DateTimeParseException) {
            // Re-thrown with the contract's rule spelled out; the original
            // message only says where parsing stopped.
            throw DateTimeParseException(
                "not a canonical UTC instant (expected uuuu-MM-ddTHH:mm:ss[.fraction up to $MAX_FRACTION_DIGITS digits]Z): $text",
                text,
                failure.errorIndex,
                failure,
            )
        }
    }
}
