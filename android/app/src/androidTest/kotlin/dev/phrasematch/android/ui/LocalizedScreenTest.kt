package dev.phrasematch.android.ui

import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.R
import dev.phrasematch.android.configuration.AppSettings
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.contract.CardVariant
import dev.phrasematch.android.contract.PreviewEvent
import dev.phrasematch.android.editor.CardEditPhase
import dev.phrasematch.android.editor.CardEditorScreen
import dev.phrasematch.android.editor.CardEditorScreenTest
import dev.phrasematch.android.editor.ConflictReview
import dev.phrasematch.android.lookup.LookupScreen
import dev.phrasematch.android.lookup.LookupScreenState
import dev.phrasematch.android.lookup.LookupState
import dev.phrasematch.android.lookup.MobileFailure
import dev.phrasematch.android.network.ClientFailure
import dev.phrasematch.android.settings.SettingsScreen
import dev.phrasematch.android.sharing.SharedLookupScreen
import dev.phrasematch.android.sharing.TextLookupActivity
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-58/12 on device (ticket #86): both activities' surfaces follow the
 * system-selected language, and localization changes nothing else.
 *
 * Every screen here is rendered under an English and a Russian configuration
 * context — the same `createConfigurationContext` mechanism the platform uses
 * when the system language differs from the device's default — supplied
 * through [LocalResources], the composition local `stringResource` reads.
 * The manifest-label test proves both activities take their labels from
 * resources, so the system language is what selects them.
 *
 * Acceptance criteria:
 * - AC3  both activities use the system-selected language: the lookup
 *   surface (MainActivity's screen) and the shared-lookup surface
 *   (TextLookupActivity's screen) render English or Russian from the
 *   configuration, and the manifest labels are resource references;
 * - AC4  activity labels and incoming-text actions are localized;
 * - AC8  no raw provider or backend message appears as fallback UI: an
 *   unknown backend code renders the generic wording, and the raw code is
 *   nowhere on screen;
 * - AC9  card content and submitted phrases remain byte-for-byte unchanged
 *   through localization: the German and English card text, the Russian
 *   source phrase and a shared phrase assert equal under both locales;
 * - AC10 locale changes do not alter requested target languages: card
 *   visibility follows the visibility setting under both locales, and the
 *   Settings selection state is the persisted value, not the locale;
 * - AC11 Russian and English instrumentation checks pass: this suite covers
 *   the ticket's four surfaces — lookup, conflict review, Settings and
 *   shared lookup — each asserted in both languages.
 */
@RunWith(AndroidJUnit4::class)
class LocalizedScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val targetContext = InstrumentationRegistry.getInstrumentation().targetContext

    private val harnesses = mutableListOf<CardEditorScreenTest.RendererHarness>()

    @After
    fun tearDown() {
        harnesses.forEach { it.scope.cancel() }
        harnesses.clear()
    }

    // ---- the configuration-context mechanism ------------------------------------

    /** A context whose configuration carries [languageTag], exactly as a
     *  device set to that language would present it. */
    private fun localizedContext(languageTag: String): Context {
        val config = Configuration(targetContext.resources.configuration)
        config.setLocales(LocaleList(Locale.forLanguageTag(languageTag)))
        return targetContext.createConfigurationContext(config)
    }

    /** Render [content] with `stringResource` resolving through the
     *  configuration context of [languageTag]. */
    private fun setContentLocalized(languageTag: String, content: @Composable () -> Unit) {
        val resources = localizedContext(languageTag).resources
        composeRule.setContent {
            CompositionLocalProvider(LocalResources provides resources) {
                MaterialTheme {
                    content()
                }
            }
        }
    }

    private fun taggedText(tag: String): String =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""

    private fun editableText(tag: String): String =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.EditableText)?.text ?: ""

    private fun pressTag(tag: String) {
        composeRule.onNodeWithTag(tag)
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
    }

    private fun assertNoTextContains(substring: String) {
        composeRule.onAllNodes(hasText(substring, substring = true))
            .assertCountEquals(0)
    }

    // ---- AC3/AC11: the lookup surface in both languages ---------------------------

    private fun lookupFailureState(failure: MobileFailure) = LookupScreenState(
        phrase = SOURCE_PHRASE_RU,
        lookup = LookupState.Failed(failure),
        failure = failure,
    )

    private fun showLookup(languageTag: String, state: LookupScreenState) {
        setContentLocalized(languageTag) {
            LookupScreen(
                state = state,
                targets = TargetVisibility.BOTH,
                onPhraseChange = {},
                onSubmit = {},
                onCancel = {},
                onRetry = {},
                onEdit = {},
                onSettings = {},
            )
        }
    }

    @Test
    fun theLookupScreenSaysItsFailuresInEnglish() {
        showLookup("en", lookupFailureState(MobileFailure.Timeout))

        composeRule.onNodeWithTag("failure.message")
            .assertTextEquals("The lookup ran out of time. Trying again may work.")
        composeRule.onNodeWithText("Try again").assertExists()
        composeRule.onNodeWithText("Look up").assertExists()
        composeRule.onNodeWithText("Search a phrase").assertExists()
    }

    @Test
    fun theLookupScreenSaysItsFailuresInRussian() {
        showLookup("ru", lookupFailureState(MobileFailure.Offline))

        composeRule.onNodeWithTag("failure.message")
            .assertTextEquals("Нет подключения к сети")
        composeRule.onNodeWithText("Повторить").assertExists()
        composeRule.onNodeWithText("Найти").assertExists()
        composeRule.onNodeWithText("Найти фразу").assertExists()
    }

    @Test
    fun anUnknownBackendCodeNeverReachesTheScreen() {
        // AC8: the raw code — an unrestricted field off the wire — stays in
        // the log; the screen says the generic situation, in Russian here.
        setContentLocalized("ru") {
            FailureMessage(
                failure = MobileFailure.Http(code = "some_future_code", retryable = true),
                onRetry = null,
            )
        }

        composeRule.onNodeWithTag("failure.message")
            .assertTextEquals("Сервер ответил на запрос ошибкой.")
        assertNoTextContains("some_future_code")
    }

    private fun germanPreview() = PreviewEvent(
        meaning = "Prying into other people's hidden affairs.",
        language = "de",
        variant = CardVariant(
            phrase = GERMAN_PHRASE,
            register = "idiomatic",
            closenessNote = "Closest German idiom.",
            example = "Ein deutsches Beispiel.",
        ),
    )

    @Test
    fun thePreliminaryAndWaitingStatesInEnglish() {
        // The German variant hidden under an English-only visibility: the
        // preliminary label and the waiting indicator, in English.
        setContentLocalized("en") {
            PreviewCard(
                preview = germanPreview(),
                targets = TargetVisibility.ENGLISH,
                modifier = Modifier.testTag("preview"),
            )
        }
        composeRule.onNodeWithTag("preview.preliminary")
            .assertTextEquals("Preliminary result")
        composeRule.onNodeWithText("Waiting for the final result…").assertExists()
    }

    @Test
    fun thePreliminaryAndWaitingStatesInRussian() {
        setContentLocalized("ru") {
            PreviewCard(
                preview = germanPreview(),
                targets = TargetVisibility.ENGLISH,
                modifier = Modifier.testTag("preview"),
            )
        }
        composeRule.onNodeWithTag("preview.preliminary")
            .assertTextEquals("Предварительный результат")
        composeRule.onNodeWithText("Ожидание окончательного результата…").assertExists()
    }

    // ---- AC3/AC4/AC9: the shared-lookup surface and the manifest labels ------------

    private fun showSharedLookup(languageTag: String) {
        setContentLocalized(languageTag) {
            SharedLookupScreen(
                state = LookupScreenState(phrase = SHARED_PHRASE),
                targets = TargetVisibility.BOTH,
                onPhraseChange = {},
                onSubmit = {},
                onCancel = {},
                onRetry = {},
                onDone = {},
                intentError = R.string.share_error_unsupported_mime,
            )
        }
    }

    @Test
    fun theSharedLookupScreenSaysItsRefusalsInEnglish() {
        showSharedLookup("en")
        composeRule.onNodeWithTag("share.error")
            .assertTextEquals("Only plain text can be looked up.")
        composeRule.onNodeWithText("Done").assertExists()
        composeRule.onNodeWithText("Look up").assertExists()
        // AC9: the shared phrase is the writer's text, byte for byte.
        assertEquals(SHARED_PHRASE, editableText("lookup.input"))
    }

    @Test
    fun theSharedLookupScreenSaysItsRefusalsInRussian() {
        showSharedLookup("ru")
        composeRule.onNodeWithTag("share.error")
            .assertTextEquals("Можно искать только простой текст.")
        composeRule.onNodeWithText("Готово").assertExists()
        composeRule.onNodeWithText("Найти").assertExists()
        assertEquals(SHARED_PHRASE, editableText("lookup.input"))
    }

    @Test
    fun bothActivitiesTakeTheirLabelsFromLocalizedResources() {
        // AC4: the labels are resource references, so the system language is
        // what selects them; no label is hard-coded in the manifest.
        val packageManager = targetContext.packageManager
        val application = packageManager.getApplicationInfo(targetContext.packageName, 0)
        assertEquals(R.string.app_name, application.labelRes)

        val textLookup = packageManager.getActivityInfo(
            ComponentName(targetContext, TextLookupActivity::class.java),
            0,
        )
        assertEquals(R.string.share_lookup_label, textLookup.labelRes)

        // The incoming-text action label, in both languages.
        assertEquals("Look up in PhraseMatch", targetContext.getString(R.string.share_lookup_label))
        assertEquals(
            "Найти в PhraseMatch",
            localizedContext("ru").getString(R.string.share_lookup_label),
        )
    }

    // ---- AC10/AC11: Settings in both languages -------------------------------------

    private fun showSettings(languageTag: String, settings: AppSettings) {
        setContentLocalized(languageTag) {
            SettingsScreen(settings = settings, onSave = {}, onBack = {})
        }
    }

    // AC10: the persisted visibility is the selection under both locales;
    // the UI language changes the words, never the value.
    private val persistedSettings = AppSettings(
        baseUrl = "https://backend.example",
        targets = TargetVisibility.GERMAN,
    )

    @Test
    fun theSettingsScreenInEnglishKeepsThePersistedSelection() {
        showSettings("en", persistedSettings)
        composeRule.onNodeWithText("Backend settings").assertExists()
        composeRule.onNodeWithText("Backend address").assertExists()
        composeRule.onNodeWithText("Visible target languages").assertExists()
        composeRule.onNodeWithText("Save").assertExists()
        composeRule.onNodeWithText("Clear backend").assertExists()
        composeRule.onNodeWithTag("settings.targets.german").assertIsSelected()
        composeRule.onNodeWithTag("settings.targets.english").assertIsNotSelected()
    }

    @Test
    fun theSettingsScreenInRussianKeepsThePersistedSelection() {
        showSettings("ru", persistedSettings)
        composeRule.onNodeWithText("Настройки сервера").assertExists()
        composeRule.onNodeWithText("Адрес сервера").assertExists()
        composeRule.onNodeWithText("Видимые языки перевода").assertExists()
        composeRule.onNodeWithText("Сохранить").assertExists()
        composeRule.onNodeWithText("Забыть сервер").assertExists()
        composeRule.onNodeWithTag("settings.targets.german").assertIsSelected()
        composeRule.onNodeWithTag("settings.targets.english").assertIsNotSelected()
    }

    // ---- AC9/AC10/AC11: card content stays verbatim in both languages --------------

    @Test
    fun cardContentIsByteForByteTheSameUnderTheEnglishLocale() {
        val card = CardEditorScreenTest.testCard()

        // English: both targets, the localized chrome, and the card's own
        // text byte for byte.
        setContentLocalized("en") {
            CardDetail(card = card, targets = TargetVisibility.BOTH)
        }
        assertCardContentVerbatim()
        composeRule.onNodeWithText("Meaning").assertExists()
        composeRule.onNodeWithText("German").assertExists()
        composeRule.onNodeWithText("English").assertExists()
        // Each target's first variant is rank 1: two localized rank labels.
        composeRule.onAllNodes(hasText("Rank 1")).assertCountEquals(2)
    }

    @Test
    fun cardContentIsByteForByteTheSameUnderTheRussianLocale() {
        val card = CardEditorScreenTest.testCard()

        // Russian: the same content and the same two targets — the visibility
        // and the text come from the card and the setting, not the locale.
        setContentLocalized("ru") {
            CardDetail(card = card, targets = TargetVisibility.BOTH)
        }
        assertCardContentVerbatim()
        composeRule.onNodeWithText("Значение").assertExists()
        composeRule.onNodeWithText("Немецкий").assertExists()
        composeRule.onNodeWithText("Английский").assertExists()
        composeRule.onAllNodes(hasText("Ранг 1")).assertCountEquals(2)
    }

    @Test
    fun targetVisibilityFollowsTheSettingNotTheLanguage() {
        // AC10: a German-only setting hides the English target under the
        // Russian locale exactly as it does under the English one.
        val card = CardEditorScreenTest.testCard()

        setContentLocalized("ru") {
            CardDetail(card = card, targets = TargetVisibility.GERMAN)
        }
        composeRule.onNodeWithText(GERMAN_PHRASE).assertExists()
        composeRule.onNodeWithText("Немецкий").assertExists()
        assertNoTextContains(ENGLISH_PHRASE)
        assertNoTextContains("Английский")
    }

    private fun assertCardContentVerbatim() {
        assertEquals(SOURCE_PHRASE_RU, taggedText("card.source.phrase"))
        composeRule.onNodeWithText(GERMAN_PHRASE).assertExists()
        composeRule.onNodeWithText(ENGLISH_PHRASE).assertExists()
        composeRule.onNodeWithText(ENGLISH_PHRASE_TWO).assertExists()
    }

    // ---- AC11: the conflict review in both languages ---------------------------------

    @Test
    fun theConflictReviewInEnglishKeepsBothCardsVerbatim() {
        val card = CardEditorScreenTest.testCard()

        setContentLocalized("en") {
            ConflictReview(draft = card.content, persisted = card, structureMatches = true)
        }
        composeRule.onNodeWithTag("editor.comparison.draft.heading")
            .assertTextEquals("Your draft")
        composeRule.onNodeWithTag("editor.comparison.persisted.heading")
            .assertTextEquals("Stored on the server")
        // Both sections carry the card verbatim: two copies of each text.
        composeRule.onAllNodes(hasText(GERMAN_PHRASE)).assertCountEquals(2)
        composeRule.onAllNodes(hasText(SOURCE_PHRASE_RU)).assertCountEquals(2)
    }

    @Test
    fun theConflictReviewInRussianKeepsBothCardsVerbatim() {
        val card = CardEditorScreenTest.testCard()

        setContentLocalized("ru") {
            ConflictReview(draft = card.content, persisted = card, structureMatches = true)
        }
        composeRule.onNodeWithTag("editor.comparison.draft.heading")
            .assertTextEquals("Ваш черновик")
        composeRule.onNodeWithTag("editor.comparison.persisted.heading")
            .assertTextEquals("Сохранено на сервере")
        // AC9: the compared cards are byte-for-byte the card's own text.
        composeRule.onAllNodes(hasText(GERMAN_PHRASE)).assertCountEquals(2)
        composeRule.onAllNodes(hasText(ENGLISH_PHRASE)).assertCountEquals(2)
        composeRule.onAllNodes(hasText(SOURCE_PHRASE_RU)).assertCountEquals(2)
    }

    @Test
    fun theEditorAnnouncesAConflictInRussianAndKeepsTheDraftVerbatim() {
        // The full editor over the shared renderer harness: a save meets a
        // 412, the re-read answers, and the conflict review appears under a
        // Russian configuration — announcing the fact in Russian while the
        // draft and the stored card stay byte-for-byte their own text.
        val harness = CardEditorScreenTest.RendererHarness().also { harnesses += it }
        val opened = CardEditorScreenTest.testCard(revision = 1)

        setContentLocalized("ru") {
            CardEditorScreen(
                viewModel = harness.viewModel,
                onBack = {},
                onSaved = {},
            )
        }

        harness.viewModel.open(UUID.fromString(opened.id))
        composeRule.waitUntil(10_000) { harness.client.callCount == 1 }
        harness.client.answerNext(opened)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.EDITING
        }

        val meaning = composeRule.onNodeWithTag("editor.meaning")
        meaning.performScrollTo()
        meaning.performTextClearance()
        meaning.performTextInput(CardEditorScreenTest.EDITED_MEANING)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.draft?.meaning == CardEditorScreenTest.EDITED_MEANING
        }

        pressTag("editor.save")
        composeRule.waitUntil(10_000) { harness.client.puts.size == 1 }
        harness.client.failNext(ClientFailure.Conflict)
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.phase == CardEditPhase.CONFLICT
        }
        composeRule.waitUntil(10_000) { harness.client.gets.size == 2 }

        harness.client.answerNext(
            CardEditorScreenTest.testCard(revision = 2, meaning = CardEditorScreenTest.PERSISTED_MEANING),
        )
        composeRule.waitUntil(10_000) {
            harness.viewModel.state.value.persistedForReview != null
        }

        // The fact, in Russian; the comparison, with both cards verbatim.
        composeRule.onNodeWithTag("editor.conflict.heading")
            .assertTextEquals("Карточка была изменена")
        composeRule.onNodeWithTag("editor.comparison.draft.heading")
            .assertTextEquals("Ваш черновик")
        composeRule.onNodeWithTag("editor.comparison.persisted.heading")
            .assertTextEquals("Сохранено на сервере")

        // The two comparison sections carry the draft's and the stored
        // card's own texts, and the form's own field keeps the writer's
        // phrase verbatim beside them: three copies of the German phrase —
        // the form's editable field plus one in each comparison section.
        composeRule.onAllNodes(hasText(GERMAN_PHRASE)).assertCountEquals(3)
        val meanings = composeRule.onAllNodesWithTag("card.meaning").fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
        }
        assertEquals(2, meanings.size)
        assertTrue(meanings.contains(CardEditorScreenTest.EDITED_MEANING))
        assertTrue(meanings.contains(CardEditorScreenTest.PERSISTED_MEANING))
        assertEquals(
            CardEditorScreenTest.EDITED_MEANING,
            editableText("editor.meaning"),
        )
    }

    // ---- the fixture texts ------------------------------------------------------------

    private companion object {
        /** A shared hand-off phrase, and the card's own texts: the Russian
         *  source and the German/English variants of the seed card. None of
         *  them is UI chrome — localization must not touch a byte. */
        const val SHARED_PHRASE = "копаться в грязном белье"
        const val SOURCE_PHRASE_RU = "копаться в грязном белье"
        const val GERMAN_PHRASE = "in fremder schmutziger Wäsche wühlen"
        const val ENGLISH_PHRASE = "dig into someone's dirty laundry"
        const val ENGLISH_PHRASE_TWO = "to dig up dirt on someone"
    }
}