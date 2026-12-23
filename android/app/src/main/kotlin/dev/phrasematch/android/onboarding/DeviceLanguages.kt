package dev.phrasematch.android.onboarding

import android.content.Context
import android.icu.util.ULocale
import android.telephony.TelephonyManager
import java.util.Locale

/** The country of the mobile network, or of the SIM card when the network
 *  reports none (a device without a registered network still knows its SIM).
 *  Neither needs a permission; a Wi-Fi-only device has neither and gets no
 *  location language at all. */
private fun deviceCountry(context: Context): String? {
    val telephony = context.getSystemService(TelephonyManager::class.java) ?: return null
    return telephony.networkCountryIso
        ?.takeIf { it.isNotBlank() }
        ?: telephony.simCountryIso?.takeIf { it.isNotBlank() }
}

/** The language of [country], or null when there is no country to ask:
 *  `und_<COUNTRY>` resolved through likely subtags, so "ru" reads as "ru"
 *  and "de" as "de". */
fun countryLanguage(country: String?): String? {
    if (country.isNullOrBlank()) return null
    return ULocale.addLikelySubtags(ULocale("und", country.uppercase(Locale.ROOT))).language
}

/** The first-launch source-language preselection for this device: the system
 *  language if supported, else the language of the mobile network's country
 *  (else the SIM's), else the first supported source language. */
fun detectDefaultSource(context: Context): String =
    defaultSourceLanguage(
        systemLanguage = Locale.getDefault().language,
        locationLanguage = countryLanguage(deviceCountry(context)),
    )