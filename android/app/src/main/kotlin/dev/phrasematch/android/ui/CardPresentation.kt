package dev.phrasematch.android.ui

import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardTarget

/** Pure presentation rules shared by the card composables (GH-58/6). No
 *  navigation, no HTTP, no persistence: every function reads immutable wire
 *  values and returns a fresh list, so rendering a card never modifies the
 *  source [CardContent]. */
object CardPresentation {

    /** The stable language filter over [CardContent.targets].
     *  [TargetVisibility.BOTH] retains the original array order and every
     *  target; [TargetVisibility.GERMAN] selects the `de` target and
     *  [TargetVisibility.ENGLISH] selects the `en` target. The result always
     *  follows the original array order, and [content] itself is never
     *  modified — the returned list is always a new instance. */
    fun visibleTargets(content: CardContent, visibility: TargetVisibility): List<CardTarget> =
        content.targets.filter { isLanguageVisible(it.language, visibility) }

    /** Whether one target language is shown under [visibility]. Shared by
     *  the target filter and by the preview card's hidden-language branch,
     *  so a preview is hidden under exactly the same rule that would hide
     *  its finished target section. */
    fun isLanguageVisible(language: String, visibility: TargetVisibility): Boolean =
        when (visibility) {
            TargetVisibility.BOTH -> true
            TargetVisibility.GERMAN -> language == "de"
            TargetVisibility.ENGLISH -> language == "en"
        }
}