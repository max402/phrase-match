package dev.phrasematch.android.onboarding

/** The source languages the backend supports today. The list is the rule's
 *  whole input: a second source language needs no new logic here, only a new
 *  entry — and the backend accepting it. */
val SUPPORTED_SOURCE_LANGUAGES: List<String> = listOf("ru")

/** Preselect one source language from the device's languages: the system
 *  language when it is supported, else the location language when that is
 *  supported, else the first supported language. Pure Kotlin so the rule is
 *  tested on the JVM without a device. */
fun defaultSourceLanguage(
    systemLanguage: String?,
    locationLanguage: String?,
    supported: List<String> = SUPPORTED_SOURCE_LANGUAGES,
): String = supported.firstOrNull { it == systemLanguage }
    ?: supported.firstOrNull { it == locationLanguage }
    ?: supported.first()