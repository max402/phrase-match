package dev.phrasematch.android.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.phrasematch.android.R
import dev.phrasematch.android.contract.CardContent
import dev.phrasematch.android.contract.CardEnvelope
import dev.phrasematch.android.contract.CardVariant
import dev.phrasematch.android.contract.CardWarning
import dev.phrasematch.android.contract.ValidationIssue
import dev.phrasematch.android.ui.FailureMessage
import dev.phrasematch.android.ui.targetLanguageLabel
import dev.phrasematch.android.ui.validationIssueMessage

/** The card-correction editor (GH-128, part of #58): a direct renderer of
 *  [CardEditorViewModel]'s state — every phase and every fact on screen comes
 *  from the ViewModel, and every interaction is one of its operations.
 *
 *  The form binds the approved editable fields of the draft — the meaning,
 *  every existing variant's phrase, register, closeness note and example,
 *  every existing warning's phrase and note, the existing usage notes and
 *  the origin's status and note — and both targets render whatever the app's
 *  target visibility is: the editor is where a correction is written over the
 *  *whole* card, so a target hidden from the lookup result is still editable
 *  here. The source phrase and the list structure are readonly: the form has
 *  no control that adds, drops or reorders an entry.
 *
 *  Save and Reload are enabled by the ViewModel's own flags
 *  ([CardEditorViewModel.canSubmit] and [CardEditorViewModel.canReload]);
 *  nothing on this screen decides eligibility itself. A conflict or a
 *  deliberate reload puts the comparison on screen through [ConflictReview],
 *  and leaving with unsaved writing goes through [DiscardDraftDialog] first —
 *  both the back button and the system back gesture.
 *
 *  A save that lands dispatches its stored snapshot to [onSaved] exactly
 *  once; the host decides where the snapshot goes (the device store already
 *  holds it, which is what lookup's stored hits and the history read from). */
@Composable
fun CardEditorScreen(
    viewModel: CardEditorViewModel,
    onBack: () -> Unit,
    onSaved: (CardEnvelope) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var discardVisible by rememberSaveable { mutableStateOf(false) }

    // Leaving with unsaved writing asks first; the dialog's confirm is the
    // only way past it.
    val requestBack: () -> Unit = {
        if (viewModel.isDirty) discardVisible = true else onBack()
    }
    BackHandler { requestBack() }

    // The stored snapshot of a landed save is dispatched once per save: the
    // effect is keyed on the snapshot itself, so recompositions of the same
    // SAVED state do not resend it.
    state.saved?.let { fetched ->
        LaunchedEffect(fetched) { onSaved(fetched.card) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
            .testTag("editor.screen"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Button(
            onClick = requestBack,
            // GH-58/13: the 48 × 48 dp minimum interactive target.
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("editor.back"),
        ) { Text(stringResource(R.string.editor_back)) }

        val draft = state.draft
        val failure = state.failure

        if (draft == null && state.phase == CardEditPhase.LOADING) {
            // The initial open, in flight: nothing to bind yet.
            EditorProgress(stringResource(R.string.editor_loading), tag = "editor.loading")
        } else if (draft == null && state.phase == CardEditPhase.LOADING_FAILED) {
            // The open failed and no draft was ever seeded: the fix is the
            // open path again, which is what the retry re-runs.
            failure?.let {
                FailureMessage(failure = it, onRetry = viewModel::retryOpen)
            }
        } else if (draft != null) {
            // A draft exists — every phase from here on keeps it on screen.
            failure?.let {
                // A save, a re-read or a deliberate reload that did not
                // answer: the verdict beside the retained draft, and no
                // retry of it here — the form's own controls are the way
                // forward.
                FailureMessage(failure = it, onRetry = null)
            }

            if (state.phase == CardEditPhase.CONFLICT &&
                state.persistedForReview == null &&
                failure == null
            ) {
                // The 412 landed and the one automatic re-read is still on
                // its way: nothing is known to be current, so no comparison
                // and no Save until a read says what is. A re-read that
                // *failed* has already answered — badly — so the failure
                // above stands alone and the deliberate Reload is the way to
                // a revision worth submitting against.
                // Explicit conflict status (GH-58/13): named text, never
                // color alone, announced once, on change.
                Text(
                    text = stringResource(R.string.editor_conflict_pending),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .testTag("editor.conflict.pending")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            when (state.phase) {
                CardEditPhase.LOADING ->
                    EditorProgress(stringResource(R.string.editor_loading), tag = "editor.loading")

                CardEditPhase.SAVING ->
                    EditorProgress(stringResource(R.string.editor_saving), tag = "editor.saving")

                else -> Unit
            }

            CardEditorForm(
                draft = draft,
                phase = state.phase,
                validationErrors = state.validationErrors,
                canSubmit = viewModel.canSubmit,
                canReload = viewModel.canReload,
                onSave = viewModel::save,
                onReload = viewModel::reloadCurrent,
                onEdit = viewModel::updateDraft,
            )

            state.persistedForReview?.let { persisted ->
                // A conflict re-read or a deliberate reload answered: the
                // current card goes on review beside the retained draft. A
                // conflict says so first — the comparison below is the
                // evidence, this is the fact.
                if (state.phase == CardEditPhase.CONFLICT) {
                    // The conflict fact (GH-58/13): a heading so the
                    // comparison below is navigable to it, announced once,
                    // on change — the comparison is the evidence, this is
                    // the fact.
                    Text(
                        text = stringResource(R.string.editor_conflict),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .testTag("editor.conflict.heading")
                            .semantics {
                                heading()
                                liveRegion = LiveRegionMode.Polite
                            },
                    )
                }
                ConflictReview(
                    draft = draft,
                    persisted = persisted,
                    structureMatches = viewModel.structureMatchesPersisted,
                )
            }
        }
    }

    if (discardVisible) {
        DiscardDraftDialog(
            onConfirm = {
                discardVisible = false
                onBack()
            },
            onDismiss = { discardVisible = false },
        )
    }
}

/** A progress line: the editor's one loading and saving affordance.
 *  Explicit in-progress text with a polite live region (GH-58/13):
 *  announced once, on change, never on identical recompositions. */
@Composable
private fun EditorProgress(text: String, tag: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .testTag(tag)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        CircularProgressIndicator(modifier = Modifier.size(20.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.secondary,
        )
    }
}

/** The editable form: the readonly source, every bound editable field of the
 *  draft in its fixed structure, the draft's own validation verdicts, and the
 *  Save and Reload controls the ViewModel's flags govern. */
@Composable
private fun CardEditorForm(
    draft: CardContent,
    phase: CardEditPhase,
    validationErrors: List<ValidationIssue>,
    canSubmit: Boolean,
    canReload: Boolean,
    onSave: () -> Unit,
    onReload: () -> Unit,
    onEdit: (CardContent) -> Unit,
) {
    // An operation in flight owns the screen: the draft it carries is the
    // draft being sent or read, not one to keep typing into.
    val fieldsEnabled = phase != CardEditPhase.SAVING && phase != CardEditPhase.LOADING

    // ---- the readonly source ------------------------------------------------

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.editor_source_label),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.secondary,
        )
        Text(
            text = draft.source.phrase,
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.testTag("editor.source.phrase"),
        )
        Text(
            text = draft.source.language,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.testTag("editor.source.language"),
        )
    }

    // ---- the meaning ----------------------------------------------------------

    EditorTextField(
        value = draft.meaning,
        labelRes = R.string.card_meaning_label,
        tag = "editor.meaning",
        enabled = fieldsEnabled,
        onValueChange = { value -> onEdit(draft.copy(meaning = value)) },
    )

    // ---- the draft's own verdicts ---------------------------------------------

    if (validationErrors.isNotEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("editor.validation"),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // The draft's verdict (GH-58/13): a heading over the issues,
            // named text rather than color, announced once, on change.
            Text(
                text = stringResource(R.string.editor_validation_heading),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .semantics {
                        heading()
                        liveRegion = LiveRegionMode.Polite
                    },
            )
            validationErrors.forEachIndexed { index, issue ->
                Text(
                    text = validationIssueMessage(issue),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("editor.validation.issue.$index"),
                )
            }
        }
    }

    // ---- both targets, in their fixed structure --------------------------------

    draft.targets.forEachIndexed { targetIndex, target ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("editor.target.$targetIndex"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // A target heading like every other (GH-58/13): heading
            // semantics so the form is navigable by heading.
            Text(
                text = targetLanguageLabel(target.language),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier
                    .testTag("editor.target.heading")
                    .semantics { heading() },
            )

            target.variants.forEachIndexed { variantIndex, variant ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("editor.variant.$targetIndex.$variantIndex"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.card_variant_rank, variantIndex + 1),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    EditorTextField(
                        value = variant.phrase,
                        labelRes = R.string.editor_field_phrase,
                        tag = "editor.variant.$targetIndex.$variantIndex.phrase",
                        enabled = fieldsEnabled,
                        onValueChange = { value ->
                            onEdit(
                                draft.withVariant(targetIndex, variantIndex) {
                                    it.copy(phrase = value)
                                },
                            )
                        },
                    )
                    EditorTextField(
                        value = variant.register,
                        labelRes = R.string.editor_field_register,
                        tag = "editor.variant.$targetIndex.$variantIndex.register",
                        enabled = fieldsEnabled,
                        onValueChange = { value ->
                            onEdit(
                                draft.withVariant(targetIndex, variantIndex) {
                                    it.copy(register = value)
                                },
                            )
                        },
                    )
                    EditorTextField(
                        value = variant.closenessNote,
                        labelRes = R.string.editor_field_closeness,
                        tag = "editor.variant.$targetIndex.$variantIndex.closeness",
                        enabled = fieldsEnabled,
                        onValueChange = { value ->
                            onEdit(
                                draft.withVariant(targetIndex, variantIndex) {
                                    it.copy(closenessNote = value)
                                },
                            )
                        },
                    )
                    EditorTextField(
                        value = variant.example,
                        labelRes = R.string.editor_field_example,
                        tag = "editor.variant.$targetIndex.$variantIndex.example",
                        enabled = fieldsEnabled,
                        onValueChange = { value ->
                            onEdit(
                                draft.withVariant(targetIndex, variantIndex) {
                                    it.copy(example = value)
                                },
                            )
                        },
                    )
                }
            }

            if (target.warnings.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.card_warnings_label),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { heading() },
                )
                target.warnings.forEachIndexed { warningIndex, warning ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("editor.warning.$targetIndex.$warningIndex"),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        EditorTextField(
                            value = warning.phrase,
                            labelRes = R.string.editor_field_phrase,
                            tag = "editor.warning.$targetIndex.$warningIndex.phrase",
                            enabled = fieldsEnabled,
                            onValueChange = { value ->
                                onEdit(
                                    draft.withWarning(targetIndex, warningIndex) {
                                        it.copy(phrase = value)
                                    },
                                )
                            },
                        )
                        EditorTextField(
                            value = warning.note,
                            labelRes = R.string.editor_field_note,
                            tag = "editor.warning.$targetIndex.$warningIndex.note",
                            enabled = fieldsEnabled,
                            onValueChange = { value ->
                                onEdit(
                                    draft.withWarning(targetIndex, warningIndex) {
                                        it.copy(note = value)
                                    },
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    // ---- the existing usage notes ----------------------------------------------

    if (draft.usageNotes.isNotEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("editor.usageNotes"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.card_usage_notes_label),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.semantics { heading() },
            )
            draft.usageNotes.forEachIndexed { noteIndex, note ->
                EditorTextField(
                    value = note,
                    labelRes = R.string.editor_usage_note_label,
                    labelArgs = arrayOf(noteIndex + 1),
                    tag = "editor.usageNote.$noteIndex",
                    enabled = fieldsEnabled,
                    onValueChange = { value ->
                        onEdit(
                            draft.copy(
                                usageNotes = draft.usageNotes.mapIndexed { index, held ->
                                    if (index == noteIndex) value else held
                                },
                            ),
                        )
                    },
                )
            }
        }
    }

    // ---- the origin -------------------------------------------------------------

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("editor.origin"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.card_origin_label),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.semantics { heading() },
        )
        EditorTextField(
            value = draft.origin.status,
            labelRes = R.string.editor_origin_status_label,
            tag = "editor.origin.status",
            enabled = fieldsEnabled,
            onValueChange = { value ->
                onEdit(draft.copy(origin = draft.origin.copy(status = value)))
            },
        )
        EditorTextField(
            value = draft.origin.note,
            labelRes = R.string.editor_origin_note_label,
            tag = "editor.origin.note",
            enabled = fieldsEnabled,
            onValueChange = { value ->
                onEdit(draft.copy(origin = draft.origin.copy(note = value)))
            },
        )
    }

    // ---- the ViewModel's own controls ---------------------------------------------

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // GH-58/13: the 48 × 48 dp minimum interactive target on both.
        Button(
            onClick = onSave,
            enabled = canSubmit,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("editor.save"),
        ) { Text(stringResource(R.string.editor_save)) }

        Button(
            onClick = onReload,
            enabled = canReload,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("editor.reload"),
        ) { Text(stringResource(R.string.editor_reload)) }
    }
}

/** One bound editable field of the draft. Every change is the writer's edit
 *  of the whole content — the ViewModel re-states the draft's verdict on it. */
@Composable
private fun EditorTextField(
    value: String,
    labelRes: Int,
    tag: String,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
    labelArgs: Array<out Any> = emptyArray(),
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        label = { Text(stringResource(labelRes, *labelArgs)) },
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag),
    )
}

/** [CardContent] with the variant at ([targetIndex], [variantIndex]) replaced
 *  by the transform's answer: the structure — counts and order — never moves. */
private fun CardContent.withVariant(
    targetIndex: Int,
    variantIndex: Int,
    transform: (CardVariant) -> CardVariant,
): CardContent = copy(
    targets = targets.mapIndexed { index, target ->
        if (index != targetIndex) {
            target
        } else {
            target.copy(
                variants = target.variants.mapIndexed { variantSlot, variant ->
                    if (variantSlot != variantIndex) variant else transform(variant)
                },
            )
        }
    },
)

/** [CardContent] with the warning at ([targetIndex], [warningIndex]) replaced
 *  by the transform's answer. */
private fun CardContent.withWarning(
    targetIndex: Int,
    warningIndex: Int,
    transform: (CardWarning) -> CardWarning,
): CardContent = copy(
    targets = targets.mapIndexed { index, target ->
        if (index != targetIndex) {
            target
        } else {
            target.copy(
                warnings = target.warnings.mapIndexed { warningSlot, warning ->
                    if (warningSlot != warningIndex) warning else transform(warning)
                },
            )
        }
    },
)

