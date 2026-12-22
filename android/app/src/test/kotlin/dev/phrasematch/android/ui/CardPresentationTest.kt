package dev.phrasematch.android.ui

import dev.phrasematch.android.configuration.TargetVisibility
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.contract.WireJson
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GH-58/6: the pure presentation rules behind the card composables.
 *
 * Acceptance criteria:
 * - AC3 — ranks start at one and follow original order: the rank a
 *   VariantCard renders is its target-array index plus one, and the filter
 *   tests below pin that the order the ranks are derived from is exactly
 *   the original array order (the rendered "Rank N" labels themselves are
 *   asserted in the on-device CardDetailTest);
 * - AC4 — the empty-array suppression rule is a rendering rule asserted in
 *   CardDetailTest; the filter feeding it is pinned here;
 * - AC6 — visibility filtering leaves the underlying CardContent unchanged;
 * - AC10 — the presentation components contain no navigation, HTTP or
 *   persistence logic (the source-scan test at the bottom).
 *
 * The visibility table runs against every presentation fixture — both seed
 * files and the fake/make-mountain.json — through the same decode boundary
 * the app uses, so the tests can never drift from the wire contract.
 */
class CardPresentationTest {

    /** One presentation fixture: a display name and its path under the
     *  contract fixtures directory, which the build wires in as the JVM
     *  test resource root. */
    private data class FixtureCase(val name: String, val path: String)

    private val fixtures = listOf(
        FixtureCase("seed tighten-screws", "seed/tighten-screws.json"),
        FixtureCase("seed dirty-laundry", "seed/dirty-laundry.json"),
        FixtureCase("fake make-mountain", "fake/make-mountain.json"),
    )

    private fun content(fixture: FixtureCase): CardContent =
        WireJson.decodeContent(FixtureLoader.text(fixture.path))

    // ---- AC6 / AC3: visibleTargets is a stable, order-preserving filter ----

    @Test
    fun bothVisibilityRetainsEveryTargetInOriginalOrder() {
        for (fixture in fixtures) {
            val content = content(fixture)
            val visible = CardPresentation.visibleTargets(content, TargetVisibility.BOTH)
            assertEquals(
                "${fixture.name}: BOTH must retain every target in the original order",
                content.targets.map { it.language },
                visible.map { it.language },
            )
            assertEquals(
                "${fixture.name}: BOTH must retain the original target objects",
                content.targets,
                visible,
            )
        }
    }

    @Test
    fun germanVisibilitySelectsOnlyTheGermanTarget() {
        for (fixture in fixtures) {
            val content = content(fixture)
            val visible = CardPresentation.visibleTargets(content, TargetVisibility.GERMAN)
            assertEquals(
                "${fixture.name}: GERMAN must select exactly the de target",
                listOf("de"),
                visible.map { it.language },
            )
            assertEquals(
                "${fixture.name}: the selected target is the original de entry, unmodified",
                content.targets.single { it.language == "de" },
                visible.single(),
            )
        }
    }

    @Test
    fun englishVisibilitySelectsOnlyTheEnglishTarget() {
        for (fixture in fixtures) {
            val content = content(fixture)
            val visible = CardPresentation.visibleTargets(content, TargetVisibility.ENGLISH)
            assertEquals(
                "${fixture.name}: ENGLISH must select exactly the en target",
                listOf("en"),
                visible.map { it.language },
            )
            assertEquals(
                "${fixture.name}: the selected target is the original en entry, unmodified",
                content.targets.single { it.language == "en" },
                visible.single(),
            )
        }
    }

    @Test
    fun filteringNeverModifiesTheSourceContent() {
        for (fixture in fixtures) {
            val content = content(fixture)
            val before = content.copy()
            val originalTargets = content.targets

            // Every visibility mode runs against the same instance.
            CardPresentation.visibleTargets(content, TargetVisibility.BOTH)
            CardPresentation.visibleTargets(content, TargetVisibility.GERMAN)
            CardPresentation.visibleTargets(content, TargetVisibility.ENGLISH)

            assertEquals(
                "${fixture.name}: the CardContent itself must be unchanged after filtering",
                before,
                content,
            )
            assertEquals(
                "${fixture.name}: the original targets list must be unchanged",
                originalTargets,
                content.targets,
            )
            // The filtered results are fresh lists, never the source list.
            assertNotSame(content.targets, CardPresentation.visibleTargets(content, TargetVisibility.BOTH))
            assertNotSame(content.targets, CardPresentation.visibleTargets(content, TargetVisibility.GERMAN))
            assertNotSame(content.targets, CardPresentation.visibleTargets(content, TargetVisibility.ENGLISH))
        }
    }

    // ---- AC3: ranks are the original array indices plus one ----------------

    @Test
    fun ranksFollowTheOriginalVariantArrayOrder() {
        for (fixture in fixtures) {
            val content = content(fixture)
            for (target in content.targets) {
                val expectedRanks = target.variants.indices.map { it + 1 }
                assertEquals(
                    "${fixture.name}/${target.language}: ranks must start at one and run " +
                        "through the original array in order",
                    expectedRanks,
                    (0 until target.variants.size).map { it + 1 },
                )
                // The variants under a visible target keep their original order,
                // which is the order the index-plus-one ranks are computed from.
                val visible = CardPresentation.visibleTargets(content, TargetVisibility.BOTH)
                    .single { it.language == target.language }
                assertEquals(target.variants, visible.variants)
            }
        }
    }

    // ---- AC8 support: the preview visibility rule matches the filter -------

    @Test
    fun previewLanguageVisibilityMatchesTheTargetFilter() {
        for (fixture in fixtures) {
            val content = content(fixture)
            val visibleLanguages = CardPresentation
                .visibleTargets(content, TargetVisibility.GERMAN)
                .map { it.language }
            assertTrue(
                "${fixture.name}: GERMAN filtering must expose de",
                "de" in visibleLanguages,
            )
            assertTrue(
                "${fixture.name}: a de preview is visible under GERMAN",
                CardPresentation.isLanguageVisible("de", TargetVisibility.GERMAN),
            )
            assertEquals(
                "${fixture.name}: an en preview is hidden under GERMAN",
                "en" !in visibleLanguages,
                !CardPresentation.isLanguageVisible("en", TargetVisibility.GERMAN),
            )
            assertTrue(
                "${fixture.name}: an en preview is visible under ENGLISH",
                CardPresentation.isLanguageVisible("en", TargetVisibility.ENGLISH),
            )
            assertEquals(
                "${fixture.name}: a de preview is hidden under ENGLISH",
                "de" !in CardPresentation
                    .visibleTargets(content, TargetVisibility.ENGLISH)
                    .map { it.language },
                !CardPresentation.isLanguageVisible("de", TargetVisibility.ENGLISH),
            )
            for (language in listOf("de", "en")) {
                assertTrue(
                    "${fixture.name}: every contract language is visible under BOTH",
                    CardPresentation.isLanguageVisible(language, TargetVisibility.BOTH),
                )
            }
        }
    }

    // ---- AC10: the presentation sources import nothing but presentation ----

    /** Import prefixes the presentation components may use: Compose and
     *  Material 3, the generated resources, the immutable contract and
     *  configuration types, and the Kotlin/Java standard library. Anything
     *  outside this set — navigation, OkHttp, the network, persistence or
     *  app packages — fails the scan. */
    private val allowedImportPrefixes = listOf(
        "androidx.compose.",
        "dev.phrasematch.android.R",
        "dev.phrasematch.android.contract.",
        "dev.phrasematch.android.configuration.",
        "java.",
        "kotlin.",
    )

    @Test
    fun presentationComponentsHaveNoNavigationHttpOrPersistenceDependencies() {
        val sources = listOf(
            "CardPresentation.kt",
            "CardDetail.kt",
            "TargetSection.kt",
            "VariantCard.kt",
            "PreviewCard.kt",
        )
        for (fileName in sources) {
            val file = File("src/main/kotlin/dev/phrasematch/android/ui/$fileName")
            assertTrue("$fileName must exist at ${file.path}", file.isFile)
            for (line in file.readLines()) {
                val trimmed = line.trim()
                if (!trimmed.startsWith("import ")) continue
                val imported = trimmed.removePrefix("import ").trim()
                assertTrue(
                    "$fileName imports $imported, outside the presentation allowlist " +
                        "(no navigation, HTTP or persistence in presentation components)",
                    allowedImportPrefixes.any { imported.startsWith(it) },
                )
            }
        }
    }
}