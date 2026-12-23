package dev.phrasematch.android.onboarding

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** GH-256 on device: the country-to-language mapping the location language
 *  comes from. `android.icu` is the platform ICU, so this case runs in
 *  instrumentation, not on the JVM. */
@RunWith(AndroidJUnit4::class)
class DeviceLanguagesTest {

    @Test
    fun mapsCountryToItsLanguage() {
        // AC4: the country's main language, and no country means no
        // language.
        assertEquals("ru", countryLanguage("ru"))
        assertEquals("de", countryLanguage("de"))
        assertNull(countryLanguage(""))
        assertNull(countryLanguage(null))
        assertNull(countryLanguage("   "))
    }
}