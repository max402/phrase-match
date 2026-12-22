package dev.phrasematch.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.LookupEvent
import dev.phrasematch.android.contract.Provenance
import dev.phrasematch.android.contract.PreviewEvent
import dev.phrasematch.android.contract.WireJson
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-58/6 on device: the card and preview composables rendered against the
 * shared contract fixtures — both seed files and fake/make-mountain.json —
 * plus the generated.sse preview event.
 *
 * Acceptance criteria:
 * - AC1 — both seed fixtures render their populated fields;
 * - AC2 — the fake fixture renders its variants and examples;
 * - AC3 — rank labels start at one and follow the original array order
 *   (pinned as the exact rendered sequence across both target sections);
 * - AC4 — empty warning and usage-note arrays produce no empty heading;
 * - AC5 — the imagery and unknown origins render distinct labels;
 * - AC6 — rendering with a visibility filter leaves the card values
 *   unchanged (the filter itself is pinned in the JVM CardPresentationTest);
 * - AC7 — every preview is explicitly labelled preliminary;
 * - AC8 — a hidden preview target keeps the preliminary meaning and the
 *   waiting indicator without revealing its variant;
 * - AC9 — long text wraps without truncation;
 * - AC11 — this whole suite passing.
 */
@RunWith(AndroidJUnit4::class)
class CardDetailTest {

    @get:Rule
    val rule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    // ---- Fixture loading ----------------------------------------------------

    /** One content document from the shared fixtures, which the build wires
     *  in as the instrumentation test assets. */
    private fun content(path: String): CardContent =
        WireJson.decodeContent(
            instrumentation.context.assets.open(path).use { input ->
                input.readBytes().toString(Charsets.UTF_8)
            }
        )

    /** The preview event carried by the generated.sse fixture: the first
     *  German variant of fake/make-mountain.json. */
    private fun generatedPreview(): PreviewEvent {
        val text = instrumentation.context.assets.open("wire/generated.sse").use { input ->
            input.readBytes().toString(Charsets.UTF_8)
        }
        val lines = text.lines()
        val eventIndex = lines.indexOfFirst { it.trim() == "event: preview" }
        assertTrue("generated.sse must carry a preview event", eventIndex >= 0)
        val data = lines[eventIndex + 1].removePrefix("data: ")
        return (WireJson.decodeEvent("preview", data) as LookupEvent.Preview).preview
    }

    /** A minimal envelope around fixture content: the presentation layer
     *  reads only [CardContent], and the wire layer has already validated
     *  the content by the time it arrives here. */
    private fun envelope(content: CardContent): CardEnvelope = CardEnvelope(
        id = "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45",
        revision = 1L,
        updatedAt = "2026-12-11T10:05:00.412377Z",
        provenance = Provenance.Seed,
        content = content,
    )

    // ---- Rendering helpers --------------------------------------------------

    private fun showCard(content: CardContent, targets: TargetVisibility) {
        rule.setContent {
            MaterialTheme {
                CardDetail(card = envelope(content), targets = targets)
            }
        }
    }

    private fun showPreview(preview: PreviewEvent, targets: TargetVisibility) {
        rule.setContent {
            MaterialTheme {
                PreviewCard(preview = preview, targets = targets)
            }
        }
    }

    /** The visible texts of every node carrying [tag], in traversal order. */
    private fun taggedTexts(tag: String): List<String> =
        rule.onAllNodesWithTag(tag).fetchSemanticsNodes().map { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: ""
        }

    private fun countOf(text: String, substring: Boolean = false): Int =
        rule.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().size

    /** The rendered width in pixels of the single node carrying [tag]. */
    private fun taggedWidth(tag: String): Int =
        rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.width.roundToInt()

    /** Asserts from the text layout that [node] wraps onto several lines
     *  with no line limit or ellipsis cutting it off. */
    private fun assertWrapsInFull(node: SemanticsNodeInteraction) {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val lastLine = layout.lineCount - 1
        assertTrue("the text must wrap onto several lines", layout.lineCount > 1)
        assertFalse("the text must not overflow its height", layout.didOverflowHeight)
        assertFalse("the text must not be ellipsized", layout.isLineEllipsized(lastLine))
        assertEquals(layout.layoutInput.text.length, layout.getLineEnd(lastLine))
    }

    // ---- AC1: both seed fixtures render their populated fields --------------

    @Test
    fun tightenScrewsSeedRendersEveryPopulatedField() {
        showCard(content("seed/tighten-screws.json"), TargetVisibility.BOTH)

        rule.onNodeWithTag("card.source.phrase").assertExists()
            .assertTextEquals("Закручивание гаек")
        rule.onNodeWithTag("card.meaning").assertExists()
            .assertTextEquals(
                "Tightening of control: making rules, oversight, or demands " +
                    "noticeably stricter, often harshly."
            )

        // Named language headings for both targets.
        assertEquals(listOf("German", "English"), taggedTexts("card.target.heading"))

        // Every variant phrase, in original order, with rank labels.
        assertEquals(
            listOf(
                "die Daumenschrauben anziehen",
                "die Zügel straffer ziehen",
                "Verschärfung",
                "to tighten the screws",
                "to crack down",
                "to tighten the reins",
            ),
            taggedTexts("card.variant.phrase"),
        )

        // Register, closeness and example lines carry the fixture values.
        rule.onNodeWithText("Register: idiomatic, vivid").assertExists()
        rule.onNodeWithText("Example: Die neue Chefin zieht die Zügel straffer.").assertExists()
        rule.onNodeWithText(
            "Why it fits: Direct image match: the same hardware metaphor for " +
                "steadily increased pressure.",
        ).assertExists()

        // Every warning phrase and note.
        rule.onNodeWithText("eine Schraube anziehen").assertExists()
        rule.onNodeWithText(
            "Literal hardware use only, turning an actual screw; the figurative " +
                "sense of tightening control needs die Daumenschrauben anziehen.",
        ).assertExists()
        rule.onNodeWithText("to screw someone over").assertExists()
        rule.onNodeWithText(
            "Means to cheat or swindle someone, not to tighten control; do not " +
                "use it as an equivalent.",
        ).assertExists()

        // All three usage notes, verbatim, and the origin status with its note.
        rule.onNodeWithTag("card.usageNote.0").assertExists()
            .assertTextEquals(
                "Imagery contrast: Russian turns nuts (гайки), German pulls " +
                    "thumbscrews (Daumenschrauben), English turns screws — related " +
                    "hardware images, none a literal copy of another."
            )
        rule.onNodeWithTag("card.usageNote.1").assertExists()
            .assertTextEquals(
                "Daumenschrauben is strongly negative and recalls torture; reserve " +
                    "it for harsh, resented control and prefer die Zügel straffer " +
                    "ziehen for firm-but-fair contexts."
            )
        rule.onNodeWithTag("card.usageNote.2").assertExists()
            .assertTextEquals(
                "Opposite direction, easing control: «ослаблять контроль», " +
                    "\"die Zügel locker lassen\", \"to loosen the reins\", " +
                    "\"to ease off\"."
            )
        rule.onNodeWithTag("card.usageNotes.heading").assertExists()
        // One warning under each target: exactly two warnings headings.
        assertEquals(2, countOf("Warnings"))
        rule.onNodeWithTag("card.origin.status").assertExists()
            .assertTextEquals("Shared imagery")
        rule.onNodeWithText(
            "Treat the nuts, thumbscrews, and screws wording as shared hardware " +
                "imagery; this card asserts no historical derivation between " +
                "the three languages.",
        ).assertExists()
    }

    @Test
    fun dirtyLaundrySeedRendersEveryPopulatedField() {
        showCard(content("seed/dirty-laundry.json"), TargetVisibility.BOTH)

        rule.onNodeWithTag("card.source.phrase").assertExists()
            .assertTextEquals("копаться в грязном белье")
        rule.onNodeWithText(
            "Prying into private embarrassments or scandals: nosily digging " +
                "through somebody's hidden, unpleasant affairs."
        ).assertExists()

        assertEquals(listOf("German", "English"), taggedTexts("card.target.heading"))
        assertEquals(
            listOf(
                "in fremder schmutziger Wäsche wühlen",
                "im Dreck wühlen",
                "in privaten Angelegenheiten schnüffeln",
                "dig into someone's dirty laundry",
                "to dig up dirt on someone",
                "to pry into private affairs",
            ),
            taggedTexts("card.variant.phrase"),
        )
        assertEquals(2, countOf("Warnings"))
        rule.onNodeWithText("schmutzige Wäsche in der Öffentlichkeit waschen").assertExists()
        rule.onNodeWithText("to air one's dirty laundry").assertExists()
        rule.onNodeWithTag("card.usageNote.0").assertExists()
            .assertTextEquals(
                "Russian «копаться» stresses repeated, fiddling, nosy digging; the " +
                    "German and English idioms carry the same disapproval, aimed " +
                    "at the meddler."
            )
        assertEquals(1, rule.onAllNodesWithTag("card.usageNote.1").fetchSemanticsNodes().size)
        assertEquals(1, rule.onAllNodesWithTag("card.usageNote.2").fetchSemanticsNodes().size)
        rule.onNodeWithTag("card.origin.status").assertExists()
            .assertTextEquals("Unknown origin")
        rule.onNodeWithText(
            "Dirty-laundry imagery recurs across European languages; possible " +
                "borrowing between the Russian and English wording is left " +
                "unasserted here.",
        ).assertExists()
    }

    // ---- AC2: the fake fixture renders its variants and examples ------------

    @Test
    fun makeMountainFakeRendersVariantsAndExamples() {
        showCard(content("fake/make-mountain.json"), TargetVisibility.BOTH)

        assertEquals(
            listOf(
                "aus einer Mücke einen Elefanten machen",
                "hochspielen",
                "übertrieben reagieren",
                "to make a mountain out of a molehill",
                "to blow something up",
                "to make a fuss",
            ),
            taggedTexts("card.variant.phrase"),
        )
        rule.onNodeWithText("Example: Ständig machen sie aus einer Mücke einen Elefanten.").assertExists()
        rule.onNodeWithText(
            "Example: Don't make a mountain out of a molehill — it is one " +
                "misspelled word."
        ).assertExists()
        // Both the German and the English headline variant are "idiomatic",
        // so that register label legitimately appears twice.
        assertEquals(2, countOf("Register: idiomatic"))
        rule.onNodeWithText("Register: informal").assertExists()
    }

    // ---- AC3: ranks start at one and follow original order ------------------

    @Test
    fun rankLabelsStartAtOneAndFollowTheOriginalArrayOrder() {
        showCard(content("seed/tighten-screws.json"), TargetVisibility.BOTH)

        // Two targets of three variants each: the rendered rank sequence is
        // exactly the original array indices plus one, de section first.
        assertEquals(
            listOf(
                "Rank 1", "Rank 2", "Rank 3",
                "Rank 1", "Rank 2", "Rank 3",
            ),
            taggedTexts("card.variant.rank"),
        )
        assertEquals(0, countOf("Rank 0"))
        assertEquals(0, countOf("Rank 4"))
    }

    // ---- AC4: empty optional arrays produce no heading ----------------------

    @Test
    fun targetWithEmptyWarningsRendersNoWarningsHeading() {
        // The fake fixture's English target carries an empty warnings array:
        // rendered alone, no warnings heading appears at all. Its usage
        // notes are populated, so that heading does appear.
        showCard(content("fake/make-mountain.json"), TargetVisibility.ENGLISH)
        assertEquals(0, countOf("Warnings"))
        assertEquals(1, countOf("Usage notes"))
    }

    @Test
    fun onlyPopulatedWarningsArraysContributeHeadings() {
        // Under BOTH, only the German target (one warning) contributes a
        // warnings heading; the empty English one contributes none.
        showCard(content("fake/make-mountain.json"), TargetVisibility.BOTH)
        assertEquals(1, countOf("Warnings"))
        assertEquals(1, countOf("Usage notes"))
    }

    @Test
    fun cardWithEmptyOptionalSectionsStillRendersItsPopulatedFields() {
        // A card whose usage notes and every warnings array are empty shows
        // neither heading while the populated fields still render.
        val fixture = content("fake/make-mountain.json")
        val bare = fixture.copy(
            usageNotes = emptyList(),
            targets = fixture.targets.map { target ->
                target.copy(warnings = emptyList())
            },
        )
        showCard(bare, TargetVisibility.BOTH)
        assertEquals(0, countOf("Usage notes"))
        assertEquals(0, countOf("Warnings"))
        assertEquals(6, taggedTexts("card.variant.phrase").size)
        rule.onNodeWithTag("card.meaning").assertExists()
    }

    // ---- AC5: imagery and unknown origins have distinct labels -------------

    @Test
    fun imageryAndUnknownOriginsRenderDistinctLabels() {
        rule.setContent {
            MaterialTheme {
                Column {
                    CardDetail(
                        card = envelope(content("seed/tighten-screws.json")),
                        targets = TargetVisibility.BOTH,
                        modifier = Modifier.testTag("card.imagery"),
                    )
                    CardDetail(
                        card = envelope(content("seed/dirty-laundry.json")),
                        targets = TargetVisibility.BOTH,
                        modifier = Modifier.testTag("card.unknown"),
                    )
                }
            }
        }

        val statusTexts = taggedTexts("card.origin.status")
        assertEquals(listOf("Shared imagery", "Unknown origin"), statusTexts)
        assertNotEquals(statusTexts[0], statusTexts[1])
    }

    // ---- AC6: visibility filtering leaves the card values unchanged --------

    @Test
    fun germanVisibilityRendersOnlyTheGermanSectionAndLeavesTheCardUnchanged() {
        val tighten = content("seed/tighten-screws.json")
        val before = tighten.copy()

        showCard(tighten, TargetVisibility.GERMAN)
        assertEquals(listOf("German"), taggedTexts("card.target.heading"))
        rule.onNodeWithText("die Daumenschrauben anziehen").assertExists()
        assertEquals(0, countOf("to tighten the screws"))
        assertEquals(0, countOf("English"))

        // The card content survived the render untouched.
        assertEquals(before, tighten)
        assertEquals(listOf("de", "en"), tighten.targets.map { it.language })
    }

    @Test
    fun englishVisibilityRendersOnlyTheEnglishSectionAndLeavesTheCardUnchanged() {
        val tighten = content("seed/tighten-screws.json")
        val before = tighten.copy()

        showCard(tighten, TargetVisibility.ENGLISH)
        assertEquals(listOf("English"), taggedTexts("card.target.heading"))
        rule.onNodeWithText("to tighten the screws").assertExists()
        assertEquals(0, countOf("die Daumenschrauben anziehen"))
        assertEquals(0, countOf("German"))

        // The card content survived the render untouched.
        assertEquals(before, tighten)
        assertEquals(listOf("de", "en"), tighten.targets.map { it.language })
    }

    // ---- AC7: every preview is explicitly labelled preliminary -------------

    @Test
    fun visiblePreviewIsLabelledPreliminaryAndShowsItsVariant() {
        val preview = generatedPreview()
        showPreview(preview, TargetVisibility.BOTH)

        rule.onNodeWithTag("preview.preliminary").assertExists()
            .assertTextEquals("Preliminary result")
        rule.onNodeWithTag("preview.meaning").assertExists()
            .assertTextEquals(preview.meaning)
        rule.onNodeWithTag("preview.target.heading").assertExists()
            .assertTextEquals("German")
        rule.onNodeWithText("aus einer Mücke einen Elefanten machen").assertExists()
        rule.onNodeWithTag("preview.waiting").assertDoesNotExist()
    }

    // ---- AC8: a hidden preview target does not reveal its variant ----------

    @Test
    fun hiddenPreviewKeepsMeaningAndWaitingWithoutTheVariant() {
        val preview = generatedPreview()

        // The generated.sse preview is German; under ENGLISH it is hidden.
        showPreview(preview, TargetVisibility.ENGLISH)
        rule.onNodeWithTag("preview.preliminary").assertExists()
            .assertTextEquals("Preliminary result")
        rule.onNodeWithTag("preview.meaning").assertExists()
            .assertTextEquals(preview.meaning)
        rule.onNodeWithTag("preview.waiting").assertExists().assertIsDisplayed()
        rule.onNodeWithTag("preview.target.heading").assertDoesNotExist()
        // No part of the hidden variant reaches the composition.
        assertEquals(0, countOf("aus einer Mücke einen Elefanten machen"))
        assertEquals(0, countOf("Exact German counterpart", substring = true))
        assertEquals(0, countOf("Ständig machen sie aus einer Mücke einen Elefanten.", substring = true))
        assertEquals(0, countOf("German"))
    }

    @Test
    fun visibleGermanPreviewUnderGermanVisibilityShowsItsVariant() {
        // The control for the hidden case above: the same preview under
        // GERMAN reveals the variant and drops the waiting indicator.
        val preview = generatedPreview()
        showPreview(preview, TargetVisibility.GERMAN)
        rule.onNodeWithTag("preview.preliminary").assertExists()
            .assertTextEquals("Preliminary result")
        rule.onNodeWithTag("preview.target.heading").assertExists()
            .assertTextEquals("German")
        rule.onNodeWithText("aus einer Mücke einen Elefanten machen").assertExists()
        rule.onNodeWithTag("preview.waiting").assertDoesNotExist()
    }

    // ---- AC9: long text wraps without truncation ----------------------------

    @Test
    fun longTextWrapsWithoutTruncation() {
        val longWord = "lang".repeat(300) // one 1200-character word, no breaks
        val longSentence = (1..40).joinToString(" ") { "wort-mit-umbauten-und-bindestrichen" }
        val base = content("fake/make-mountain.json")
        val stretched = base.copy(
            source = base.source.copy(phrase = longWord),
            targets = base.targets.map { target ->
                target.copy(
                    variants = target.variants.map { variant ->
                        variant.copy(example = "$longSentence $longSentence")
                    }
                )
            },
        )

        // A scrolling parent, so the screen height never cuts a text off.
        rule.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CardDetail(card = envelope(stretched), targets = TargetVisibility.BOTH)
                }
            }
        }

        assertWrapsInFull(rule.onNodeWithTag("card.source.phrase"))
        assertWrapsInFull(rule.onAllNodesWithTag("card.variant.example")[0])

        val screenWidth = instrumentation.targetContext.resources.displayMetrics.widthPixels
        // The full text is present (nothing clipped out of the value) and
        // the rendered node stays within the screen: a single word this
        // long can only fit by soft-wrapping.
        rule.onNodeWithText(longWord).assertExists()
        assertTrue(
            "the source phrase node must wrap within the screen, was " +
                taggedWidth("card.source.phrase"),
            taggedWidth("card.source.phrase") in 1..screenWidth,
        )
        // The doubled long sentence survives whole inside the labeled
        // example line (no truncation of the value).
        assertTrue(
            "the long example must render in full, got: " +
                taggedTexts("card.variant.example").firstOrNull(),
            taggedTexts("card.variant.example").any {
                it == "Example: $longSentence $longSentence"
            },
        )
    }
}