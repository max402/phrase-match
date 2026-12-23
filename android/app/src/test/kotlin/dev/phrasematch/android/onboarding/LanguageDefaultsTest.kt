package dev.phrasematch.android.onboarding

import org.junit.Assert.assertEquals
import org.junit.Test

/** GH-256 on the JVM: the first-launch source-language preselection rule.
 *  The rule is written against the supported list, so these cases exercise
 *  it with a two-language list as well as the shipped one. */
class LanguageDefaultsTest {

    @Test
    fun systemLanguageWinsWhenSupported() {
        // AC1: a supported system language beats a different supported
        // location language.
        assertEquals(
            "uk",
            defaultSourceLanguage("uk", "ru", listOf("ru", "uk")),
        )
    }

    @Test
    fun locationLanguageUsedWhenSystemUnsupported() {
        // AC2: an unsupported system language falls through to a supported
        // location language.
        assertEquals(
            "uk",
            defaultSourceLanguage("en", "uk", listOf("ru", "uk")),
        )
    }

    @Test
    fun firstSupportedUsedWhenNeitherSupported() {
        // AC3: with neither language supported — and with both null — the
        // first supported source language is chosen.
        assertEquals(
            "ru",
            defaultSourceLanguage("en", "de", listOf("ru", "uk")),
        )
        assertEquals("ru", defaultSourceLanguage(null, null))
    }
}