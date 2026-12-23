package dev.phrasematch.android.editor

import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.FixtureLoader
import dev.phrasematch.android.network.ClientFailure
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One row of `contract/fixtures/mobile/edit-scenarios.json` (issue #60), decoded
 *  exactly as the vectors write it. The field meanings are ADR 0001's, normative for
 *  both clients: `baseRevision` is the revision the draft was built from and the exact
 *  `If-Match` a save carries; `currentRevision` is the revision the client *holds*
 *  afterwards — the saved card's on a 200, the single automatic re-read's on a 412, and
 *  null when that re-read failed; `structureMatches` compares the draft with the card
 *  the client holds; `draftRetained` says the writer's text survives; `canResubmit` says
 *  the conflict may be resolved by one explicit save. */
@Serializable
private data class EditScenarioVector(
    val id: String,
    val baseRevision: Long,
    val putStatus: Int,
    val currentRevision: Long?,
    val structureMatches: Boolean,
    val draftRetained: Boolean,
    val canResubmit: Boolean,
)

/**
 * The four shared edit vectors of issue #60, driven through this editor and read back as
 * its own observables.
 *
 * The mapping every row asserts:
 * - `baseRevision` — the revision the one PUT actually carried;
 * - `currentRevision` — [CardEditState.submitRevision], with
 *   [CardEditState.persistedForReview] holding the card that read found;
 * - `structureMatches` — [CardEditorViewModel.structureMatchesPersisted];
 * - `draftRetained` — the draft is still the writer's own edit, which on a 200 it is
 *   not, because the accepted content replaced it (and the accepted content is spelled
 *   differently from the submission, so adoption cannot pass by the editor never
 *   re-seeding);
 * - `canResubmit` — eligibility to retry the conflict: read as
 *   [CardEditorViewModel.canSubmit] on a conflict row, and then as what an explicit Save
 *   puts on the wire. True means the retry is one new PUT against the fresh revision
 *   carrying the retained draft; false on a conflict row means an explicit Save sends
 *   nothing at all;
 * - and for every row, the automatic path is exactly one PUT and no re-read GET: nothing
 *   resubmits behind a conflict, and the only automatic read is the one the stale PUT
 *   earned.
 */
class EditScenarioTest {

    @Test
    fun theFourSharedEditScenariosHold() {
        val scenarios = loadEditScenarios()

        // A renamed, added or reordered row is a different vector set, and the scenario
        // names below are the ones ADR 0001 pins.
        assertEquals(
            listOf("successful-save", "stale-save-reread-succeeded", "stale-save-reread-failed", "stale-save-structure-changed"),
            scenarios.map { it.id },
        )

        for (scenario in scenarios) {
            runScenario(scenario)
        }
    }

    private fun runScenario(scenario: EditScenarioVector) {
        editorTest { harness ->
            val base = editorCard(revision = scenario.baseRevision)
            harness.openToEditing(base)
            val edit = editedDraft(base)
            harness.type(edit)

            harness.pressSave()
            assertEquals(
                "scenario ${scenario.id}: the PUT did not carry the revision the draft was built from",
                ClientCall.Put(editorCardId, edit, scenario.baseRevision),
                harness.client.puts.single(),
            )

            when {
                scenario.putStatus == 200 -> runAccepted(scenario, harness, edit)
                scenario.putStatus == 412 && scenario.currentRevision != null ->
                    runConflictWithReread(scenario, harness, edit)

                scenario.putStatus == 412 -> runConflictWithAFailedReread(scenario, harness, edit)

                else -> throw AssertionError("scenario ${scenario.id}: unhandled putStatus ${scenario.putStatus}")
            }

            // The vector's draft-retention verdict, read off the draft itself.
            assertEquals(
                "scenario ${scenario.id}: the draft-retention verdict is wrong",
                scenario.draftRetained,
                harness.state.draft == edit,
            )

            // One PUT and no more, whatever the outcome: nothing resubmits by itself.
            assertEquals(
                "scenario ${scenario.id}: the automatic path sent ${harness.client.puts.size} PUTs",
                1,
                harness.client.puts.size,
            )
            val automaticReads = if (scenario.putStatus == 412) 2 else 1
            assertEquals(
                "scenario ${scenario.id}: expected $automaticReads GETs (the open${if (scenario.putStatus == 412) " and the one automatic re-read" else ""}), got ${harness.client.gets.size}",
                automaticReads,
                harness.client.gets.size,
            )

            // `canResubmit` on a conflict row: the eligibility flag itself, and then what
            // an explicit Save does with it.
            if (harness.state.phase == CardEditPhase.CONFLICT) {
                assertEquals(
                    "scenario ${scenario.id}: canSubmit disagrees with the vector's canResubmit",
                    scenario.canResubmit,
                    harness.viewModel.canSubmit,
                )
                if (scenario.canResubmit) {
                    harness.pressSave()
                    assertEquals(
                        "scenario ${scenario.id}: the retry did not carry the fresh revision and the retained draft",
                        ClientCall.Put(editorCardId, edit, scenario.currentRevision!!),
                        harness.client.puts.last(),
                    )
                } else {
                    harness.pressSave()
                    assertEquals(
                        "scenario ${scenario.id}: a blocked conflict still sent a PUT",
                        1,
                        harness.client.puts.size,
                    )
                }
            } else {
                assertEquals(CardEditPhase.SAVED, harness.state.phase)
                assertFalse(
                    "scenario ${scenario.id}: a 200 is not a conflict, so the vector says there is nothing to retry",
                    scenario.canResubmit,
                )
            }
        }
    }

    /** A 200: the returned card is adopted, written to the cache on its own, and consumes
     *  the draft. */
    private fun runAccepted(
        scenario: EditScenarioVector,
        harness: EditorHarness,
        edit: CardContent,
    ) {
        val advanced = scenario.currentRevision
        assertTrue("scenario ${scenario.id}: a 200 must report the revision it advanced to", advanced != null)
        val returned = editorCard(
            revision = advanced!!,
            content = edit.copy(meaning = "${edit.meaning} | what the backend stored"),
        )

        harness.acceptSave(returned)

        assertEquals(CardEditPhase.SAVED, harness.state.phase)
        assertEquals(advanced, harness.state.submitRevision)
        assertEquals(returned.content, harness.state.draft)
        assertNull("scenario ${scenario.id}: a save left a card on review", harness.state.persistedForReview)
        assertEquals(
            "scenario ${scenario.id}: the save did not upsert the snapshot",
            listOf(returned),
            harness.store.upserts,
        )
        assertTrue("scenario ${scenario.id}: the correction wrote device history", harness.store.historyRows.isEmpty())
        assertTrue("scenario ${scenario.id}: the structure verdict moved on a 200", harness.viewModel.structureMatchesPersisted)
        assertFalse("scenario ${scenario.id}: the editor stayed dirty after saving", harness.viewModel.isDirty)
    }

    /** A 412 whose re-read found the current card: the draft is kept, the card is put on
     *  review, and the structure verdict is the one only that read could give. */
    private fun runConflictWithReread(
        scenario: EditScenarioVector,
        harness: EditorHarness,
        edit: CardContent,
    ) {
        harness.rejectSaveWithConflict()
        val current = editorCard(
            revision = scenario.currentRevision!!,
            content = if (scenario.structureMatches) {
                seedContent.copy(meaning = "Someone else saved a wording of the same shape.")
            } else {
                withDivergedStructure(editorCard(revision = scenario.currentRevision!!)).content
            },
        )
        harness.answerReadWith(current)

        assertEquals(CardEditPhase.CONFLICT, harness.state.phase)
        assertEquals("scenario ${scenario.id}: the re-read card is not the one on review", current, harness.state.persistedForReview)
        assertEquals("scenario ${scenario.id}: the submission revision did not follow the re-read", scenario.currentRevision, harness.state.submitRevision)
        assertEquals(edit, harness.state.draft)
        assertEquals(
            "scenario ${scenario.id}: the structure verdict is wrong",
            scenario.structureMatches,
            harness.viewModel.structureMatchesPersisted,
        )
        if (!scenario.structureMatches) {
            assertTrue(
                "scenario ${scenario.id}: a diverged structure was not named in the draft's own verdict",
                harness.state.validationErrors.any { it.code == "structure_changed" },
            )
        }
        assertTrue("scenario ${scenario.id}: a conflict left no draft on screen", harness.viewModel.isDirty)
    }

    /** A 412 whose re-read failed: the draft survives, no revision is claimed, and no
     *  resubmission is eligible until a read the writer asked for answers. */
    private fun runConflictWithAFailedReread(
        scenario: EditScenarioVector,
        harness: EditorHarness,
        edit: CardContent,
    ) {
        harness.rejectSaveWithConflict()
        harness.failReadWith(ClientFailure.Unreachable)

        assertNull("scenario ${scenario.id}: a failed re-read put a card on review", harness.state.persistedForReview)
        assertEquals(
            "scenario ${scenario.id}: the submission revision moved without a read",
            scenario.baseRevision,
            harness.state.submitRevision,
        )
        assertEquals(edit, harness.state.draft)
        assertTrue(
            "scenario ${scenario.id}: a structure verdict was claimed without a re-read",
            harness.viewModel.structureMatchesPersisted,
        )
        assertEquals(
            "scenario ${scenario.id}: a conflict whose re-read failed offered resubmission",
            scenario.canResubmit,
            harness.viewModel.canSubmit,
        )
        assertTrue("scenario ${scenario.id}: a failed re-read offered no way to read again", harness.viewModel.canReload)
    }

    /** The vectors as the repository wrote them: `contract/fixtures/mobile/edit-scenarios.json`,
     *  read through the same loader the wire tests use. */
    private fun loadEditScenarios(): List<EditScenarioVector> =
        Json.decodeFromString<List<EditScenarioVector>>(FixtureLoader.text("mobile/edit-scenarios.json"))
}
