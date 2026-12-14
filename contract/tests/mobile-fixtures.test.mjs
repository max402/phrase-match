// Mobile behavioural contract tests (ticket #60, GH-57.1).
//
// The three JSON arrays in contract/fixtures/mobile/ are the executable form of
// ADR 0001 (docs/adr/0001-native-mobile-clients.md): the normalization rule,
// the lookup state machine, and the revision-conflict behaviour that the iOS
// (GH-57) and Android (GH-58) clients must both implement. Each platform's
// unit tests run these same vectors against its own client code.
//
// The three validation functions below are the contract for the vectors
// themselves: they return undefined for valid input and throw AssertionError
// for invalid input, so a fixture edit that breaks an invariant fails
// `npm --prefix contract test` instead of shipping a contradictory vector.
// Negative coverage mutates in-memory copies, never the files on disk.
//
// Runs offline with `npm --prefix contract test` on Node 24, like
// contract.test.mjs: only these files are read, no database, no credentials.

import { readFileSync, existsSync, statSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import { WIRE_SCHEMAS } from "../wire-schemas.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const contractDir = path.resolve(here, "..");
const wireDir = path.join(contractDir, "fixtures", "wire");

const readJson = (rel) => JSON.parse(readFileSync(path.join(contractDir, rel), "utf8"));

// ---------------------------------------------------------------------------
// The normalization reference, identical to the one contract.test.mjs pins and
// to backend PhraseNormalization: NFC, collapse Unicode White_Space runs to a
// single U+0020, trim ASCII spaces, lowercase (root locale), NFC again. The
// control-character rule stays separate: U+000A and U+0085 normalize to spaces
// yet make the input invalid (RequestValidator.kt, poc-plan §3).
// ---------------------------------------------------------------------------

const WHITE_SPACE_RE = /\p{White_Space}+/gu;
const CONTROL_RE = /[\p{Cc}]/u; // C0, DEL and C1, which includes U+0085 NEL
const MAX_PHRASE_CODE_POINTS = 160;

const normalizePhrase = (value) =>
  value
    .normalize("NFC")
    .replace(WHITE_SPACE_RE, " ")
    .replace(/^ +| +$/gu, "")
    .toLowerCase()
    .normalize("NFC");

const codePointLength = (value) => Array.from(value).length;

const expectedValidity = (input) => {
  const length = codePointLength(input);
  if (length < 1 || length > MAX_PHRASE_CODE_POINTS) return false;
  if (CONTROL_RE.test(input)) return false;
  return normalizePhrase(input) !== "";
};

// ---------------------------------------------------------------------------
// Shared validation helpers
// ---------------------------------------------------------------------------

const KEBAB_CASE_RE = /^[a-z0-9]+(?:-[a-z0-9]+)*$/;

const assertFields = (object, fields, where) => {
  assert.ok(
    object !== null && typeof object === "object" && !Array.isArray(object),
    `${where}: must be an object`,
  );
  for (const field of fields) {
    assert.ok(Object.hasOwn(object, field), `${where}: missing required field "${field}"`);
  }
  const allowed = new Set(fields);
  for (const key of Object.keys(object)) {
    assert.ok(allowed.has(key), `${where}: unknown field "${key}"`);
  }
};

const assertKebabId = (id, where) => {
  assert.equal(typeof id, "string", `${where}: id must be a string`);
  assert.ok(KEBAB_CASE_RE.test(id), `${where}: id "${id}" must be stable unique kebab-case`);
};

const assertUniqueIds = (items, kind) => {
  const seen = new Set();
  for (const item of items) {
    assert.ok(!seen.has(item.id), `${kind}: duplicate scenario id "${item.id}"`);
    seen.add(item.id);
  }
};

const assertArray = (value, kind) => {
  assert.ok(Array.isArray(value), `${kind}: must be a JSON array`);
  return value;
};

// ---------------------------------------------------------------------------
// validateNormalizationCases
// ---------------------------------------------------------------------------

/**
 * Checks one NormalizationCase = {id, input, normalized, valid}:
 * - the field set, types and a kebab-case id;
 * - `normalized` is exactly the reference normalization of `input`, and is
 *   itself a fixed point (the final NFC pass makes the rule idempotent);
 * - `valid` is exactly the request-validation answer for `input`: 1..160
 *   Unicode code points, no control character, non-empty after normalization.
 */
export function validateNormalizationCases(cases) {
  assertArray(cases, "normalization cases");
  for (const [index, testCase] of cases.entries()) {
    const where = `normalization case ${index}`;
    assertFields(testCase, ["id", "input", "normalized", "valid"], where);
    assertKebabId(testCase.id, where);
    assert.equal(typeof testCase.input, "string", `${where} (${testCase.id}): input must be a string`);
    assert.equal(
      typeof testCase.normalized,
      "string",
      `${where} (${testCase.id}): normalized must be a string`,
    );
    assert.equal(typeof testCase.valid, "boolean", `${where} (${testCase.id}): valid must be a boolean`);
  }
  assertUniqueIds(cases, "normalization");

  for (const { id, input, normalized, valid } of cases) {
    assert.equal(
      normalized,
      normalizePhrase(input),
      `case "${id}": normalized must be the reference normalization of input`,
    );
    assert.equal(
      normalizePhrase(normalized),
      normalized,
      `case "${id}": normalized must be a fixed point of normalization`,
    );
    assert.equal(
      valid,
      expectedValidity(input),
      `case "${id}": valid must match the request rules (1-${MAX_PHRASE_CODE_POINTS} code points, no control characters, non-empty after normalization)`,
    );
  }
  return undefined;
}

// ---------------------------------------------------------------------------
// validateLookupScenarios
// ---------------------------------------------------------------------------

const STATE_NAMES = new Set(["idle", "submitting", "provisional", "complete", "failed"]);
const STIMULI = new Set([
  "normal",
  "omit-preview",
  "error-after-preview",
  "eof-after-preview",
  "cancel-after-preview",
  "supersede-after-preview",
  "provider-timeout",
  "offline-cached",
  "offline-empty",
]);
const OFFLINE_STIMULI = new Set(["offline-cached", "offline-empty"]);
// The eleven deliveries the ticket names, each pinned to the fixture and stimulus
// that produce it. A name is part of the contract: `generated-without-preview`
// replaying `stored.sse` is a stored hit, not a generated completion that never
// sent a preview, and `offline-hit` needs no fixture at all.
const REQUIRED_LOOKUP_CASES = [
  ["stored-success", "stored.sse", "normal"],
  ["generated-success", "generated.sse", "normal"],
  ["generated-without-preview", "generated.sse", "omit-preview"],
  ["unsupported-phrase", "error.sse", "normal"],
  ["preview-then-error", "generated.sse", "error-after-preview"],
  ["interrupted", "generated.sse", "eof-after-preview"],
  ["cancelled", "generated.sse", "cancel-after-preview"],
  ["superseded", "generated.sse", "supersede-after-preview"],
  ["provider-timeout", "error.sse", "provider-timeout"],
  ["offline-hit", null, "offline-cached"],
  ["offline-miss", null, "offline-empty"],
];
const LOOKUP_ERROR_CODES = new Set(WIRE_SCHEMAS.lookupError.properties.code.enum);
const EVENT_STATE = { accepted: "submitting", preview: "provisional", complete: "complete", lookup_error: "failed" };

/** Parses the event frames of one wire SSE fixture: [{event, data}] in order. */
function readStreamFrames(fixture) {
  const full = path.join(wireDir, fixture);
  const text = readFileSync(full, "utf8");
  const lines = text.split(/\r\n|\r|\n/);
  const frames = [];
  for (let i = 0; i < lines.length; i += 1) {
    if (!lines[i].startsWith("event:")) continue;
    const event = lines[i].slice("event:".length).trim();
    const next = lines[i + 1] ?? "";
    const data = next.startsWith("data:") ? next.slice("data:".length).trim() : null;
    frames.push({ event, data });
  }
  return frames;
}

/**
 * The deterministic delivery one scenario describes: the states the client must
 * observe (after collapsing consecutive equal states), and the failure code and
 * retryability it must present. Stimulus semantics are ADR 0001:
 * - `normal` replays the fixture stream;
 * - `omit-preview` drops the preview frame from a stream that has one, leaving a
 *   completion the client must reach without provisional content;
 * - `error-after-preview` delivers generated.sse's accepted+preview, then the
 *   lookup_error frame from error.sse in place of complete;
 * - `eof-after-preview` truncates after preview: EOF with no terminal event;
 * - `cancel-after-preview` ends in idle; `supersede-after-preview` stops
 *   observation of the retired request at provisional. In both the shared
 *   harness still delivers the fixture's complete event, queued after the
 *   cancellation or retirement, and that late callback may change neither
 *   the visible state nor a write count (ADR 0001, lookup vocabulary);
 * - `provider-timeout` substitutes the {provider_timeout, retryable:true}
 *   envelope into the fixture's lookup_error frame;
 * - the offline stimuli have no fixture: the request itself cannot reach the
 *   backend, so both end `failed` and write nothing. `offline-cached` shows the
 *   device snapshot read-only alongside that failure (it is a read, not a
 *   delivery); `offline-empty` has no snapshot to show. Both are retryable.
 */
function expectedDelivery(scenario) {
  const { fixture, stimulus } = scenario;
  if (stimulus === "offline-cached") {
    return { states: ["submitting", "failed"], failureCode: null, retryable: true };
  }
  if (stimulus === "offline-empty") {
    return { states: ["submitting", "failed"], failureCode: null, retryable: true };
  }

  const frames = readStreamFrames(fixture);
  const errorFrame = frames.find((frame) => frame.event === "lookup_error");
  const errorData = errorFrame ? JSON.parse(errorFrame.data) : null;
  const hasPreview = frames.some((frame) => frame.event === "preview");
  const baseStates = frames.map((frame) => {
    assert.ok(
      Object.hasOwn(EVENT_STATE, frame.event),
      `fixture "${fixture}": unexpected event "${frame.event}"`,
    );
    return EVENT_STATE[frame.event];
  });

  switch (stimulus) {
    case "normal":
      return {
        states: baseStates,
        failureCode: errorData ? errorData.code : null,
        retryable: errorData ? errorData.retryable : null,
      };
    case "omit-preview":
      // The stimulus drops the preview frame, so it only means something for a
      // stream that has one: replaying a preview-free stored hit under
      // `omit-preview` would silently drop the generated-completion-without-a-
      // preview coverage the vectors exist to pin.
      assert.ok(hasPreview, `scenario "${scenario.id}": omit-preview needs a preview frame to drop in "${fixture}"`);
      return {
        states: baseStates.filter((state) => state !== "provisional"),
        failureCode: errorData ? errorData.code : null,
        retryable: errorData ? errorData.retryable : null,
      };
    case "error-after-preview": {
      assert.ok(hasPreview, `scenario "${scenario.id}": error-after-preview needs a preview frame in "${fixture}"`);
      const error = JSON.parse(
        readStreamFrames("error.sse").find((frame) => frame.event === "lookup_error").data,
      );
      return { states: ["submitting", "provisional", "failed"], failureCode: error.code, retryable: error.retryable };
    }
    case "eof-after-preview":
      assert.ok(hasPreview, `scenario "${scenario.id}": eof-after-preview needs a preview frame in "${fixture}"`);
      return { states: ["submitting", "provisional", "failed"], failureCode: null, retryable: true };
    case "cancel-after-preview":
      assert.ok(hasPreview, `scenario "${scenario.id}": cancel-after-preview needs a preview frame in "${fixture}"`);
      return { states: ["submitting", "provisional", "idle"], failureCode: null, retryable: null };
    case "supersede-after-preview":
      assert.ok(
        hasPreview,
        `scenario "${scenario.id}": supersede-after-preview needs a preview frame in "${fixture}"`,
      );
      return { states: ["submitting", "provisional"], failureCode: null, retryable: null };
    case "provider-timeout":
      assert.ok(
        errorFrame,
        `scenario "${scenario.id}": provider-timeout substitutes the lookup_error envelope; "${fixture}" must carry one`,
      );
      return { states: ["submitting", "failed"], failureCode: "provider_timeout", retryable: true };
    default:
      assert.fail(`scenario "${scenario.id}": unknown stimulus "${stimulus}"`);
  }
}

/**
 * Checks one LookupScenario = {id, fixture, stimulus, states, failureCode,
 * retryable, cacheWrites, deviceHistoryWrites}:
 * - the field set, types and a kebab-case id;
 * - the stimulus is one of the nine permitted stimuli; the fixture is null
 *   exactly for the offline stimuli and otherwise names an existing file under
 *   contract/fixtures/wire/;
 * - the eleven ids the ticket names are all present, each paired with the
 *   fixture and stimulus that make it the delivery its name describes;
 * - the states are known names with no consecutive repeats, and equal the
 *   deterministic delivery the fixture plus stimulus produce;
 * - failureCode is null or a wire lookup_error code, and retryable is
 *   boolean-or-null, both matching that delivery;
 * - the write counts are 0 or 1 each, and **each** count is 1 exactly when the
 *   scenario ends in `complete` and 0 otherwise (AC6): one cache write on a
 *   superseded request, or one history write on a cancellation, is a
 *   contradiction, not a pass. For supersession only the retired request's
 *   writes are counted: zero.
 */
export function validateLookupScenarios(scenarios) {
  assertArray(scenarios, "lookup scenarios");
  for (const [index, scenario] of scenarios.entries()) {
    const where = `lookup scenario ${index}`;
    assertFields(
      scenario,
      ["id", "fixture", "stimulus", "states", "failureCode", "retryable", "cacheWrites", "deviceHistoryWrites"],
      where,
    );
    assertKebabId(scenario.id, where);
    assert.ok(
      scenario.fixture === null || typeof scenario.fixture === "string",
      `${where} (${scenario.id}): fixture must be a string or null`,
    );
    assert.ok(Array.isArray(scenario.states), `${where} (${scenario.id}): states must be an array`);
    assert.ok(
      scenario.retryable === null || typeof scenario.retryable === "boolean",
      `${where} (${scenario.id}): retryable must be a boolean or null`,
    );
    assert.ok(
      Number.isInteger(scenario.cacheWrites),
      `${where} (${scenario.id}): cacheWrites must be an integer`,
    );
    assert.ok(
      Number.isInteger(scenario.deviceHistoryWrites),
      `${where} (${scenario.id}): deviceHistoryWrites must be an integer`,
    );
  }
  assertUniqueIds(scenarios, "lookup");

  for (const [id, requiredFixture, requiredStimulus] of REQUIRED_LOOKUP_CASES) {
    const scenario = scenarios.find((candidate) => candidate.id === id);
    assert.ok(scenario, `lookup: the vectors must define the "${id}" delivery`);
    assert.equal(
      scenario.fixture,
      requiredFixture,
      `scenario "${id}": this delivery replays "${requiredFixture}"`,
    );
    assert.equal(
      scenario.stimulus,
      requiredStimulus,
      `scenario "${id}": this delivery uses the "${requiredStimulus}" stimulus`,
    );
  }

  for (const scenario of scenarios) {
    const { id, fixture, stimulus, states, failureCode, retryable, cacheWrites, deviceHistoryWrites } = scenario;

    assert.ok(STIMULI.has(stimulus), `scenario "${id}": stimulus "${stimulus}" is not one of the permitted stimuli`);
    if (OFFLINE_STIMULI.has(stimulus)) {
      assert.equal(fixture, null, `scenario "${id}": an offline case has fixture null`);
    } else {
      assert.equal(typeof fixture, "string", `scenario "${id}": a wire case must name a fixture`);
      assert.ok(!path.isAbsolute(fixture), `scenario "${id}": fixture must be relative to contract/fixtures/wire/`);
      const full = path.join(wireDir, fixture);
      assert.ok(
        full.startsWith(wireDir + path.sep),
        `scenario "${id}": fixture "${fixture}" must sit under contract/fixtures/wire/`,
      );
      assert.ok(existsSync(full) && statSync(full).isFile(), `scenario "${id}": fixture "${fixture}" does not exist`);
    }

    for (const state of states) {
      assert.ok(STATE_NAMES.has(state), `scenario "${id}": "${state}" is not a state name`);
    }
    for (let i = 1; i < states.length; i += 1) {
      assert.notEqual(
        states[i],
        states[i - 1],
        `scenario "${id}": consecutive equal states must be collapsed before comparison`,
      );
    }
    assert.equal(states[0], "submitting", `scenario "${id}": an explicit submission always opens the sequence`);

    const expected = expectedDelivery(scenario);
    assert.deepEqual(states, expected.states, `scenario "${id}": state sequence must match the ${stimulus} delivery`);
    assert.equal(
      failureCode,
      expected.failureCode,
      `scenario "${id}": failureCode must match the ${stimulus} delivery`,
    );
    assert.equal(retryable, expected.retryable, `scenario "${id}": retryable must match the ${stimulus} delivery`);

    assert.ok(
      failureCode === null || LOOKUP_ERROR_CODES.has(failureCode),
      `scenario "${id}": failureCode "${failureCode}" is not a wire lookup_error code or null`,
    );

    for (const [field, value] of [
      ["cacheWrites", cacheWrites],
      ["deviceHistoryWrites", deviceHistoryWrites],
    ]) {
      assert.ok(value === 0 || value === 1, `scenario "${id}": ${field} must be 0 or 1, found ${value}`);
    }
    // Each counter independently follows the ending: a conjunction here would
    // let a lone cache write on a superseded request, or a lone history write on
    // a cancellation, pass as "not both".
    const finalState = states.at(-1);
    const expectedWrites = finalState === "complete" ? 1 : 0;
    assert.equal(
      cacheWrites,
      expectedWrites,
      `scenario "${id}": only a completion writes the card snapshot; a ${finalState} lookup writes none`,
    );
    assert.equal(
      deviceHistoryWrites,
      expectedWrites,
      `scenario "${id}": only a completion appends a history entry; a ${finalState} lookup appends none`,
    );
  }
  return undefined;
}

// ---------------------------------------------------------------------------
// validateEditScenarios
// ---------------------------------------------------------------------------

// The PUT /cards/{id} outcomes documented in poc-plan §4.
const PUT_STATUSES = new Set([200, 400, 404, 412, 428]);

/**
 * Checks one EditScenario = {id, baseRevision, putStatus, currentRevision,
 * structureMatches, draftRetained, canResubmit}. Field meanings are ADR 0001:
 * baseRevision is the If-Match revision the draft was built from; currentRevision
 * is the revision the client holds for the card afterwards — the revision of the
 * Card a 200 PUT returned, or the revision the single automatic re-read (GET)
 * found after a 412, and null only when that re-read failed; structureMatches says
 * whether the draft's structure still matches the card structure the client holds,
 * which is false only when a successfully re-read card diverged; draftRetained says
 * the draft survives the outcome; canResubmit says the conflict may be retried
 * explicitly.
 *
 * Invariants:
 * - 200: the revision the returned card carries advanced by exactly one, the draft
 *   was consumed, and there is no conflict to retry;
 * - any status that did not save (400, 404, 412, 428) keeps the draft;
 * - 412: the re-read revision, when present, is newer than baseRevision, and a
 *   diverged structure presupposes the successful re-read that revealed it, so a
 *   structure-changed vector never claims a re-read that produced nothing;
 * - canResubmit is exactly "a 412, a fresh revision held, and a structure that
 *   still matches" — never on a 200, never after a failed re-read, never on a
 *   diverged structure, and never on 400, 404 or 428. A 412 never triggers a second
 *   automatic PUT; the retry is explicit.
 * - the four named save scenarios are present, and each carries exactly the
 *   `putStatus`, the `currentRevision` relationship to `baseRevision` and the
 *   three booleans its row in the ADR edit table fixes.
 */

// The four save outcomes the ADR edit table fixes, each pinned to the revision
// relationship and the three booleans its name describes. `revision` says how
// `currentRevision` must relate to `baseRevision`: "advanced" is exactly one more
// (the card a 200 returns), "newer" is strictly greater (a 412 re-read found a
// fresher card), "lost" is null (the re-read failed). Pinning the named ids keeps
// a vector from renaming an outcome out from under the name that documents it: the
// generic rules alone still accept a stale-save-reread-succeeded whose re-read
// found nothing, or one wearing that name on a 400.
const REQUIRED_EDIT_CASES = [
  { id: "successful-save", putStatus: 200, revision: "advanced", structureMatches: true, draftRetained: false, canResubmit: false },
  { id: "stale-save-reread-succeeded", putStatus: 412, revision: "newer", structureMatches: true, draftRetained: true, canResubmit: true },
  { id: "stale-save-reread-failed", putStatus: 412, revision: "lost", structureMatches: true, draftRetained: true, canResubmit: false },
  { id: "stale-save-structure-changed", putStatus: 412, revision: "newer", structureMatches: false, draftRetained: true, canResubmit: false },
];

export function validateEditScenarios(scenarios) {
  assertArray(scenarios, "edit scenarios");
  for (const [index, scenario] of scenarios.entries()) {
    const where = `edit scenario ${index}`;
    assertFields(
      scenario,
      ["id", "baseRevision", "putStatus", "currentRevision", "structureMatches", "draftRetained", "canResubmit"],
      where,
    );
    assertKebabId(scenario.id, where);
    assert.ok(
      Number.isInteger(scenario.baseRevision) && scenario.baseRevision >= 1,
      `${where} (${scenario.id}): baseRevision must be a positive integer`,
    );
    assert.ok(Number.isInteger(scenario.putStatus), `${where} (${scenario.id}): putStatus must be an integer`);
    assert.ok(
      scenario.currentRevision === null ||
        (Number.isInteger(scenario.currentRevision) && scenario.currentRevision >= 1),
      `${where} (${scenario.id}): currentRevision must be a positive integer or null`,
    );
    for (const field of ["structureMatches", "draftRetained", "canResubmit"]) {
      assert.equal(typeof scenario[field], "boolean", `${where} (${scenario.id}): ${field} must be a boolean`);
    }
  }
  assertUniqueIds(scenarios, "edit");

  for (const required of REQUIRED_EDIT_CASES) {
    const scenario = scenarios.find((candidate) => candidate.id === required.id);
    assert.ok(scenario, `edit: the vectors must define the "${required.id}" outcome`);
    assert.equal(
      scenario.putStatus,
      required.putStatus,
      `scenario "${required.id}": this outcome answers HTTP ${required.putStatus}`,
    );
    if (required.revision === "advanced") {
      assert.equal(
        scenario.currentRevision,
        scenario.baseRevision + 1,
        `scenario "${required.id}": a 200 returns the card at ${scenario.baseRevision} + 1`,
      );
    } else if (required.revision === "newer") {
      assert.ok(
        typeof scenario.currentRevision === "number" && scenario.currentRevision > scenario.baseRevision,
        `scenario "${required.id}": this outcome's re-read found a revision newer than ${scenario.baseRevision}`,
      );
    } else {
      assert.equal(
        scenario.currentRevision,
        null,
        `scenario "${required.id}": this outcome's re-read failed, so it holds no revision`,
      );
    }
    for (const field of ["structureMatches", "draftRetained", "canResubmit"]) {
      assert.equal(
        scenario[field],
        required[field],
        `scenario "${required.id}": the edit table fixes ${field} at ${required[field]} for this outcome`,
      );
    }
  }

  for (const scenario of scenarios) {
    const { id, baseRevision, putStatus, currentRevision, structureMatches, draftRetained, canResubmit } = scenario;
    assert.ok(PUT_STATUSES.has(putStatus), `scenario "${id}": putStatus ${putStatus} is not a documented PUT outcome`);

    if (putStatus === 200) {
      assert.equal(
        currentRevision,
        baseRevision + 1,
        `scenario "${id}": currentRevision is the revision the card a 200 PUT returned carries: ${baseRevision} + 1`,
      );
      assert.ok(structureMatches, `scenario "${id}": a successful save implies the structure still matches`);
      assert.ok(!draftRetained, `scenario "${id}": a successful save consumes the draft`);
    } else {
      assert.ok(draftRetained, `scenario "${id}": a save that did not succeed (${putStatus}) keeps the draft`);
    }
    if (putStatus === 412) {
      assert.ok(
        currentRevision === null || currentRevision > baseRevision,
        `scenario "${id}": a re-read after a 412 either failed (null) or found a revision newer than ${baseRevision}`,
      );
    }
    if (!structureMatches) {
      assert.ok(
        putStatus === 412 && currentRevision !== null,
        `scenario "${id}": a diverged structure is known only from a card the re-read actually returned`,
      );
    }
    assert.equal(
      canResubmit,
      putStatus === 412 && currentRevision !== null && structureMatches,
      `scenario "${id}": canResubmit is a 412 whose re-read found a newer revision with a matching structure, nothing else`,
    );
  }
  return undefined;
}

// ---------------------------------------------------------------------------
// The fixtures on disk
// ---------------------------------------------------------------------------

describe("mobile fixtures: the shipped vectors validate", () => {
  const normalization = readJson("fixtures/mobile/normalization.json");
  const lookupScenarios = readJson("fixtures/mobile/lookup-scenarios.json");
  const editScenarios = readJson("fixtures/mobile/edit-scenarios.json");

  it("validateNormalizationCases returns undefined for the shipped file", () => {
    assert.strictEqual(validateNormalizationCases(normalization), undefined);
  });

  it("validateLookupScenarios returns undefined for the shipped file", () => {
    assert.strictEqual(validateLookupScenarios(lookupScenarios), undefined);
  });

  it("validateEditScenarios returns undefined for the shipped file", () => {
    assert.strictEqual(validateEditScenarios(editScenarios), undefined);
  });
});

describe("mobile fixtures: normalization coverage (AC3, AC4)", () => {
  const cases = readJson("fixtures/mobile/normalization.json");
  const byId = Object.fromEntries(cases.map((c) => [c.id, c]));
  const NBSP = " ";
  const NEL = "";

  it("covers NBSP, combining characters, punctuation, е versus ё, controls, blank input and both length boundaries", () => {
    for (const id of [
      "nbsp",
      "combining-diaeresis",
      "punctuation-preserved",
      "e-and-yo-distinct",
      "e-not-folded-to-yo",
      "control-newline",
      "control-nel",
      "whitespace-only",
      "empty-input",
      "length-160-valid",
      "length-161-invalid",
    ]) {
      assert.ok(Object.hasOwn(byId, id), `the vectors must cover "${id}"`);
    }
  });

  it("the nbsp vector collapses NBSP runs and folds case (the ticket's example shape)", () => {
    const { input, normalized, valid } = byId.nbsp;
    assert.ok(input.includes(NBSP), "the nbsp vector must actually contain U+00A0");
    assert.equal(normalized, "делать из мухи слона");
    assert.equal(valid, true);
  });

  it("the combining vector composes е + U+0308 to ё, and е versus ё stay distinct keys", () => {
    assert.ok(byId["combining-diaeresis"].input.includes("̈"), "must carry a combining diaeresis");
    assert.equal(byId["combining-diaeresis"].normalized, "всё");
    assert.equal(byId["combining-diaeresis"].valid, true);
    assert.equal(byId["e-and-yo-distinct"].normalized, "всё");
    assert.equal(byId["e-not-folded-to-yo"].normalized, "все");
    assert.notEqual(
      byId["e-and-yo-distinct"].normalized,
      byId["e-not-folded-to-yo"].normalized,
      "е must not fold into ё",
    );
  });

  it("punctuation survives normalization", () => {
    assert.equal(byId["punctuation-preserved"].normalized, "делать из мухи слона!");
  });

  it("AC4: the input а\\nб normalizes to а б and remains invalid", () => {
    assert.equal(byId["control-newline"].input, "а\nб");
    assert.equal(byId["control-newline"].normalized, "а б");
    assert.equal(byId["control-newline"].valid, false);
  });

  it("U+0085 NEL collapses like whitespace yet is still a rejected control character", () => {
    assert.equal(byId["control-nel"].input, `а${NEL}б`);
    assert.equal(byId["control-nel"].normalized, "а б");
    assert.equal(byId["control-nel"].valid, false);
  });

  it("blank input cannot key a card", () => {
    assert.equal(byId["whitespace-only"].normalized, "");
    assert.equal(byId["whitespace-only"].valid, false);
    assert.equal(byId["empty-input"].valid, false);
  });

  it("both length boundaries are actual code-point-exact strings with a supplementary-plane character", () => {
    for (const [id, length, valid] of [
      ["length-160-valid", 160, true],
      ["length-161-invalid", 161, false],
    ]) {
      const { input } = byId[id];
      assert.equal(codePointLength(input), length, `${id}: the JSON must hold the real string, not an expression`);
      assert.ok(
        Array.from(input).some((ch) => ch.codePointAt(0) > 0xffff),
        `${id}: must include a supplementary-plane character, which a UTF-16 counter over-counts`,
      );
      assert.equal(byId[id].valid, valid, `${id}: the 160-code-point limit accepts and 161 rejects`);
      assert.equal(normalizePhrase(input), input, `${id}: normalization is the identity on the boundary string`);
    }
  });
});

describe("mobile fixtures: lookup scenarios (AC5, AC6)", () => {
  const scenarios = readJson("fixtures/mobile/lookup-scenarios.json");
  const byId = Object.fromEntries(scenarios.map((s) => [s.id, s]));

  it("defines all eleven required scenarios", () => {
    for (const id of [
      "stored-success",
      "generated-success",
      "generated-without-preview",
      "unsupported-phrase",
      "preview-then-error",
      "interrupted",
      "cancelled",
      "superseded",
      "provider-timeout",
      "offline-hit",
      "offline-miss",
    ]) {
      assert.ok(Object.hasOwn(byId, id), `the vectors must define "${id}"`);
    }
  });

  it("each required id pairs with the fixture and stimulus that make it that delivery (AC5)", () => {
    // `generated-without-preview` on stored.sse would replay a stored hit that
    // never had a preview to omit, quietly removing the generated completion
    // without provisional content from both clients' inputs.
    for (const [id, fixture, stimulus] of REQUIRED_LOOKUP_CASES) {
      assert.equal(byId[id].fixture, fixture, `${id}: replays ${fixture}`);
      assert.equal(byId[id].stimulus, stimulus, `${id}: uses the ${stimulus} stimulus`);
    }
    assert.equal(byId["generated-without-preview"].states.includes("provisional"), false);
    assert.equal(byId["generated-without-preview"].states.at(-1), "complete");
  });

  it("generated-success matches the ticket's worked example", () => {
    assert.deepEqual(byId["generated-success"], {
      id: "generated-success",
      fixture: "generated.sse",
      stimulus: "normal",
      states: ["submitting", "provisional", "complete"],
      failureCode: null,
      retryable: null,
      cacheWrites: 1,
      deviceHistoryWrites: 1,
    });
  });

  it("every scenario has a deterministic stimulus and an expected state sequence (AC5)", () => {
    for (const scenario of scenarios) {
      assert.ok(STIMULI.has(scenario.stimulus), `${scenario.id}: stimulus must be one of the nine`);
      const expected = expectedDelivery(scenario);
      assert.deepEqual(scenario.states, expected.states, `${scenario.id}`);
      assert.ok(scenario.states.length >= 2, `${scenario.id}: a scenario must show at least one transition`);
    }
  });

  it("AC6: only a successful completion has one cache write and one device-history write", () => {
    for (const scenario of scenarios) {
      const expectedWrites = scenario.states.at(-1) === "complete" ? 1 : 0;
      assert.equal(scenario.cacheWrites, expectedWrites, `${scenario.id}: card snapshot cache`);
      assert.equal(scenario.deviceHistoryWrites, expectedWrites, `${scenario.id}: device history`);
    }
    assert.equal(byId["stored-success"].cacheWrites, 1);
    assert.equal(byId["generated-success"].deviceHistoryWrites, 1);
    assert.equal(byId["unsupported-phrase"].cacheWrites, 0);
    assert.equal(byId["unsupported-phrase"].deviceHistoryWrites, 0);
    // Nothing that never completed persists anything, in either store.
    for (const id of ["interrupted", "cancelled", "superseded", "provider-timeout", "offline-hit"]) {
      assert.equal(byId[id].cacheWrites, 0, `${id}: a lookup that never completed caches nothing`);
      assert.equal(byId[id].deviceHistoryWrites, 0, `${id}: a lookup that never completed records nothing`);
    }
  });

  it("an offline hit is a failed lookup shown beside a read-only snapshot, not a completion", () => {
    assert.deepEqual(byId["offline-hit"], {
      id: "offline-hit",
      fixture: null,
      stimulus: "offline-cached",
      states: ["submitting", "failed"],
      failureCode: null,
      retryable: true,
      cacheWrites: 0,
      deviceHistoryWrites: 0,
    });
    // The snapshot the client displays is the one the earlier completion stored;
    // reading it offline neither re-writes the cache nor appends a history entry.
    assert.equal(byId["offline-hit"].states.includes("complete"), false);
  });

  it("cancellation ends in idle and supersession stops observation of the retired request at provisional", () => {
    assert.equal(byId.cancelled.states.at(-1), "idle");
    assert.deepEqual(byId.superseded.states, ["submitting", "provisional"]);
    // Only the retired request's writes are counted for supersession: zero.
    assert.equal(byId.superseded.cacheWrites, 0);
    assert.equal(byId.superseded.deviceHistoryWrites, 0);
  });

  it("the offline cases have fixture null; the wire cases name existing fixtures", () => {
    for (const id of ["offline-hit", "offline-miss"]) {
      assert.equal(byId[id].fixture, null, `${id}: offline cases have fixture null`);
    }
    for (const scenario of scenarios) {
      if (scenario.fixture !== null) {
        assert.ok(existsSync(path.join(wireDir, scenario.fixture)), `${scenario.id}: ${scenario.fixture}`);
      }
    }
  });

  it("failure codes and retryability follow the delivered envelopes", () => {
    assert.equal(byId["unsupported-phrase"].failureCode, "unsupported_phrase");
    assert.equal(byId["unsupported-phrase"].retryable, false);
    assert.equal(byId["preview-then-error"].failureCode, "unsupported_phrase");
    assert.equal(byId["preview-then-error"].retryable, false);
    assert.equal(byId["provider-timeout"].failureCode, "provider_timeout");
    assert.equal(byId["provider-timeout"].retryable, true);
    // Client-classified failures carry no server envelope but stay retryable:
    // the broken transport, and both offline endings, whose request never reached
    // the backend even when a snapshot is shown beside it.
    for (const id of ["interrupted", "offline-hit", "offline-miss"]) {
      assert.equal(byId[id].failureCode, null, `${id}`);
      assert.equal(byId[id].retryable, true, `${id}`);
    }
    // Non-failed endings carry neither.
    for (const id of ["stored-success", "generated-success", "generated-without-preview", "cancelled", "superseded"]) {
      assert.equal(byId[id].failureCode, null, `${id}`);
      assert.equal(byId[id].retryable, null, `${id}`);
    }
  });
});

describe("mobile fixtures: edit scenarios (AC7)", () => {
  const scenarios = readJson("fixtures/mobile/edit-scenarios.json");
  const byId = Object.fromEntries(scenarios.map((s) => [s.id, s]));

  it("defines all four save scenarios", () => {
    for (const id of ["successful-save", "stale-save-reread-succeeded", "stale-save-reread-failed", "stale-save-structure-changed"]) {
      assert.ok(Object.hasOwn(byId, id), `the vectors must define "${id}"`);
    }
  });

  it("successful-save matches the ticket's worked example", () => {
    assert.deepEqual(byId["successful-save"], {
      id: "successful-save",
      baseRevision: 3,
      putStatus: 200,
      currentRevision: 4,
      structureMatches: true,
      draftRetained: false,
      canResubmit: false,
    });
  });

  it("stale-save-reread-failed matches the ticket's worked example", () => {
    assert.deepEqual(byId["stale-save-reread-failed"], {
      id: "stale-save-reread-failed",
      baseRevision: 3,
      putStatus: 412,
      currentRevision: null,
      structureMatches: true,
      draftRetained: true,
      canResubmit: false,
    });
  });

  it("the four scenarios express the expected draft and conflict behaviour (AC7)", () => {
    // currentRevision is the revision the client holds afterwards: the one the
    // card a 200 PUT returned carries, or the one the single automatic re-read
    // found after a 412. A conflict always keeps the draft; only a 412 whose
    // re-read found a newer revision with a matching structure makes an explicit
    // resubmission eligible. A 412 never triggers a second automatic PUT, so
    // canResubmit is always a user action.
    const stale = ["stale-save-reread-succeeded", "stale-save-reread-failed", "stale-save-structure-changed"];
    assert.equal(byId["successful-save"].putStatus, 200);
    assert.equal(byId["successful-save"].currentRevision, byId["successful-save"].baseRevision + 1);
    assert.equal(byId["successful-save"].draftRetained, false);
    assert.equal(byId["successful-save"].canResubmit, false);
    for (const id of stale) {
      assert.equal(byId[id].putStatus, 412, `${id}: a stale revision answers 412`);
      assert.equal(byId[id].draftRetained, true, `${id}: a conflict keeps the draft`);
    }
    assert.equal(byId["stale-save-reread-succeeded"].canResubmit, true);
    assert.ok(byId["stale-save-reread-succeeded"].currentRevision > byId["stale-save-reread-succeeded"].baseRevision);
    assert.equal(byId["stale-save-reread-failed"].currentRevision, null);
    assert.equal(byId["stale-save-reread-failed"].canResubmit, false);
    // A diverged structure is known only from a card the re-read returned, so this
    // scenario must hold a re-read result, not a null.
    assert.equal(byId["stale-save-structure-changed"].structureMatches, false);
    assert.notEqual(byId["stale-save-structure-changed"].currentRevision, null);
    assert.ok(byId["stale-save-structure-changed"].currentRevision > byId["stale-save-structure-changed"].baseRevision);
    assert.equal(byId["stale-save-structure-changed"].canResubmit, false);
  });
});

describe("mobile fixtures: negative cases mutate in-memory copies (AC8)", () => {
  const normalization = readJson("fixtures/mobile/normalization.json");
  const lookupScenarios = readJson("fixtures/mobile/lookup-scenarios.json");
  const editScenarios = readJson("fixtures/mobile/edit-scenarios.json");

  const clone = (value) => structuredClone(value);
  const throwsAssertion = (fn, label) => assert.throws(fn, assert.AssertionError, label);
  const throwsAssertionMessage = (fn, needle, label) =>
    assert.throws(fn, (err) => err instanceof assert.AssertionError && err.message.includes(needle), label);

  it("normalization: a wrong normalized string, a wrong valid flag, and a non-fixed point all fail", () => {
    let mutated = clone(normalization);
    mutated.find((c) => c.id === "e-and-yo-distinct").normalized = "все"; // ё folded into е
    throwsAssertion(() => validateNormalizationCases(mutated), "normalized must equal the reference rule");

    mutated = clone(normalization);
    mutated.find((c) => c.id === "control-newline").valid = true; // AC4 must stay invalid
    throwsAssertion(() => validateNormalizationCases(mutated), "valid must match the request rules");

    mutated = clone(normalization);
    mutated.find((c) => c.id === "combining-diaeresis").normalized = "всё"; // decomposed, not NFC
    throwsAssertion(() => validateNormalizationCases(mutated), "normalized must be the composed fixed point");
  });

  it("normalization: duplicate ids, non-kebab ids, and missing or extra fields fail", () => {
    const duplicated = clone(normalization);
    duplicated.push(clone(duplicated[0]));
    throwsAssertion(() => validateNormalizationCases(duplicated), "duplicate ids (AC8)");

    const badId = clone(normalization);
    badId[0].id = "NBSP Case";
    throwsAssertion(() => validateNormalizationCases(badId), "ids must be kebab-case");

    const missing = clone(normalization);
    delete missing[1].normalized;
    throwsAssertion(() => validateNormalizationCases(missing), "required fields");

    const extra = clone(normalization);
    extra[2].note = "extra";
    throwsAssertion(() => validateNormalizationCases(extra), "unknown fields");

    const notAnArray = { cases: normalization };
    throwsAssertion(() => validateNormalizationCases(notAnArray), "the fixture is a JSON array");
  });

  it("lookup: an invalid fixture reference reaches the filesystem check (AC8)", () => {
    // Mutating a required id trips the required-pair check before the fixture file
    // is ever opened, so clone a valid row under a fresh id — one no required pair
    // pins — and break only its fixture path, so the filesystem rule is what fails.
    const missing = clone(lookupScenarios);
    missing.push({
      ...clone(missing.find((s) => s.id === "stored-success")),
      id: "missing-fixture-ref",
      fixture: "missing.sse",
    });
    throwsAssertionMessage(
      () => validateLookupScenarios(missing),
      "does not exist",
      "a wire fixture that does not exist fails the filesystem check",
    );

    const traversal = clone(lookupScenarios);
    traversal.push({
      ...clone(traversal.find((s) => s.id === "stored-success")),
      id: "traversal-fixture-ref",
      fixture: "../seed/dirty-laundry.json",
    });
    throwsAssertionMessage(
      () => validateLookupScenarios(traversal),
      "must sit under contract/fixtures/wire/",
      "a fixture path that escapes contract/fixtures/wire/ is rejected",
    );

    const absolute = clone(lookupScenarios);
    absolute.push({
      ...clone(absolute.find((s) => s.id === "stored-success")),
      id: "absolute-fixture-ref",
      fixture: path.join(wireDir, "stored.sse"),
    });
    throwsAssertionMessage(
      () => validateLookupScenarios(absolute),
      "fixture must be relative to contract/fixtures/wire/",
      "an absolute path to an existing wire fixture is rejected",
    );

    const trailingSlash = clone(lookupScenarios);
    trailingSlash.push({
      ...clone(trailingSlash.find((s) => s.id === "stored-success")),
      id: "trailing-slash-fixture-ref",
      fixture: "stored.sse/",
    });
    throwsAssertionMessage(
      () => validateLookupScenarios(trailingSlash),
      "does not exist",
      "a trailing slash on a wire fixture file fails the filesystem check",
    );
  });

  it("lookup: duplicate ids fail (AC8)", () => {
    const mutated = clone(lookupScenarios);
    mutated.push(clone(mutated[1]));
    throwsAssertion(() => validateLookupScenarios(mutated), "duplicate scenario ids");
  });

  it("lookup: an unknown stimulus, uncollapsed states and a bad state name fail", () => {
    const badStimulus = clone(lookupScenarios);
    badStimulus.find((s) => s.id === "cancelled").stimulus = "cancel-everything";
    throwsAssertion(() => validateLookupScenarios(badStimulus), "permitted stimuli only");

    const uncollapsed = clone(lookupScenarios);
    uncollapsed.find((s) => s.id === "stored-success").states = ["submitting", "submitting", "complete"];
    throwsAssertion(() => validateLookupScenarios(uncollapsed), "consecutive equal states must be collapsed");

    const badState = clone(lookupScenarios);
    badState.find((s) => s.id === "generated-success").states = ["submitting", "provisional", "done"];
    throwsAssertion(() => validateLookupScenarios(badState), "state names are idle, submitting, provisional, complete, failed");

    const badOrder = clone(lookupScenarios);
    badOrder.find((s) => s.id === "generated-success").states = ["provisional", "submitting", "complete"];
    throwsAssertion(() => validateLookupScenarios(badOrder), "an explicit submission opens the sequence");
  });

  it("lookup: wrong write counts, wrong states and mismatched failure metadata fail", () => {
    const wrongWrites = clone(lookupScenarios);
    const failedScenario = wrongWrites.find((s) => s.id === "unsupported-phrase");
    failedScenario.cacheWrites = 1;
    failedScenario.deviceHistoryWrites = 1;
    throwsAssertion(() => validateLookupScenarios(wrongWrites), "AC6: a failed lookup writes nothing");

    const missingWrites = clone(lookupScenarios);
    missingWrites.find((s) => s.id === "stored-success").deviceHistoryWrites = 0;
    throwsAssertion(() => validateLookupScenarios(missingWrites), "a completion writes one cache and one history entry");

    const missingCache = clone(lookupScenarios);
    missingCache.find((s) => s.id === "generated-success").cacheWrites = 0;
    throwsAssertion(() => validateLookupScenarios(missingCache), "a completion writes the card snapshot too");

    // One-sided writes: each counter is tied to the ending on its own, so a lone
    // cache write on a retired request or a lone history write on a cancellation
    // fails instead of satisfying a conjunction.
    for (const [id, field] of [
      ["interrupted", "cacheWrites"],
      ["interrupted", "deviceHistoryWrites"],
      ["cancelled", "cacheWrites"],
      ["cancelled", "deviceHistoryWrites"],
      ["superseded", "cacheWrites"],
      ["superseded", "deviceHistoryWrites"],
      ["offline-hit", "cacheWrites"],
      ["offline-hit", "deviceHistoryWrites"],
    ]) {
      const oneSided = clone(lookupScenarios);
      oneSided.find((s) => s.id === id)[field] = 1;
      throwsAssertion(() => validateLookupScenarios(oneSided), `AC6: a lone ${field} on the "${id}" lookup`);
    }

    const wrongStates = clone(lookupScenarios);
    wrongStates.find((s) => s.id === "interrupted").states = ["submitting", "provisional"];
    throwsAssertion(() => validateLookupScenarios(wrongStates), "EOF before a terminal event ends in failed");

    const wrongCode = clone(lookupScenarios);
    wrongCode.find((s) => s.id === "provider-timeout").failureCode = "unsupported_phrase";
    throwsAssertion(() => validateLookupScenarios(wrongCode), "provider-timeout substitutes the provider_timeout envelope");

    const unknownCode = clone(lookupScenarios);
    unknownCode.find((s) => s.id === "unsupported-phrase").failureCode = "internal_error";
    throwsAssertion(() => validateLookupScenarios(unknownCode), "failureCode must be a wire lookup_error code or null");
  });

  it("lookup: the offline fixture rule fails in both directions", () => {
    const offlineWithFixture = clone(lookupScenarios);
    offlineWithFixture.find((s) => s.id === "offline-hit").fixture = "stored.sse";
    throwsAssertion(() => validateLookupScenarios(offlineWithFixture), "an offline case has fixture null");

    const wireWithNull = clone(lookupScenarios);
    wireWithNull.find((s) => s.id === "stored-success").fixture = null;
    throwsAssertion(() => validateLookupScenarios(wireWithNull), "a wire case must name a fixture");
  });

  it("lookup: an offline hit promoted to a completion fails", () => {
    const promoted = clone(lookupScenarios);
    const offlineHit = promoted.find((s) => s.id === "offline-hit");
    offlineHit.states = ["submitting", "complete"];
    offlineHit.retryable = null;
    offlineHit.cacheWrites = 1;
    offlineHit.deviceHistoryWrites = 1;
    throwsAssertion(
      () => validateLookupScenarios(promoted),
      "an offline read serves a snapshot beside a failed lookup; it neither completes nor writes",
    );
  });

  it("lookup: a delivery swapped onto another fixture fails", () => {
    const swappedFixture = clone(lookupScenarios);
    swappedFixture.find((s) => s.id === "generated-without-preview").fixture = "stored.sse";
    throwsAssertion(() => validateLookupScenarios(swappedFixture), "generated-without-preview replays generated.sse");

    const swappedStimulus = clone(lookupScenarios);
    swappedStimulus.find((s) => s.id === "generated-without-preview").stimulus = "normal";
    throwsAssertion(() => validateLookupScenarios(swappedStimulus), "generated-without-preview drops a preview frame");

    // The same rule for a delivery the ticket does not name: `omit-preview` on a
    // stream that has no preview omits nothing, so it cannot be that stimulus.
    const vacuous = clone(lookupScenarios);
    vacuous.push({
      id: "stored-hit-as-no-preview",
      fixture: "stored.sse",
      stimulus: "omit-preview",
      states: ["submitting", "complete"],
      failureCode: null,
      retryable: null,
      cacheWrites: 1,
      deviceHistoryWrites: 1,
    });
    throwsAssertion(() => validateLookupScenarios(vacuous), "omit-preview needs a preview frame to drop");
  });

  it("edit: duplicate ids and unknown PUT statuses fail", () => {
    const duplicated = clone(editScenarios);
    duplicated.push(clone(duplicated[0]));
    throwsAssertion(() => validateEditScenarios(duplicated), "duplicate scenario ids");

    const badStatus = clone(editScenarios);
    badStatus.find((s) => s.id === "successful-save").putStatus = 201;
    throwsAssertion(() => validateEditScenarios(badStatus), "PUT /cards/{id} outcomes are 200, 400, 404, 412, 428");
  });

  it("edit: draft, revision and resubmit invariants fail when broken", () => {
    let mutated = clone(editScenarios);
    mutated.find((s) => s.id === "successful-save").draftRetained = true;
    throwsAssertion(() => validateEditScenarios(mutated), "a successful save consumes the draft");

    mutated = clone(editScenarios);
    mutated.find((s) => s.id === "successful-save").currentRevision = 5;
    throwsAssertion(() => validateEditScenarios(mutated), "a successful save advances the revision by exactly one");

    mutated = clone(editScenarios);
    mutated.find((s) => s.id === "stale-save-reread-failed").canResubmit = true;
    throwsAssertion(() => validateEditScenarios(mutated), "no fresh revision means no eligible retry");

    mutated = clone(editScenarios);
    mutated.find((s) => s.id === "stale-save-reread-succeeded").draftRetained = false;
    throwsAssertion(() => validateEditScenarios(mutated), "a stale save keeps the draft");

    mutated = clone(editScenarios);
    mutated.find((s) => s.id === "stale-save-structure-changed").canResubmit = true;
    throwsAssertion(() => validateEditScenarios(mutated), "a diverged structure makes a blind retry ineligible");

    mutated = clone(editScenarios);
    const stale = mutated.find((s) => s.id === "stale-save-reread-succeeded");
    stale.currentRevision = stale.baseRevision; // the re-read found nothing newer
    throwsAssertion(() => validateEditScenarios(mutated), "a re-read after a 412 finds a newer revision or fails");

    mutated = clone(editScenarios);
    mutated.find((s) => s.id === "stale-save-structure-changed").currentRevision = null;
    throwsAssertion(
      () => validateEditScenarios(mutated),
      "a diverged structure presupposes a card the re-read actually returned",
    );

    mutated = clone(editScenarios);
    mutated.push({
      ...clone(mutated.find((s) => s.id === "stale-save-reread-succeeded")),
      id: "bad-request-claims-divergence",
      putStatus: 400,
      currentRevision: 3,
      structureMatches: false,
      canResubmit: false,
    });
    throwsAssertionMessage(
      () => validateEditScenarios(mutated),
      "a diverged structure is known only from a card the re-read actually returned",
      "a bad request cannot report structural divergence",
    );

    mutated = clone(editScenarios);
    mutated.find((s) => s.id === "stale-save-reread-succeeded").putStatus = 400; // malformed, not a conflict
    throwsAssertion(
      () => validateEditScenarios(mutated),
      "canResubmit is eligibility to retry a 412 conflict, never another status",
    );

    mutated = clone(editScenarios);
    mutated.find((s) => s.id === "successful-save").canResubmit = true;
    throwsAssertion(() => validateEditScenarios(mutated), "a saved draft leaves no conflict to retry");

    mutated = clone(editScenarios);
    mutated.find((s) => s.id === "stale-save-reread-failed").draftRetained = false;
    throwsAssertion(() => validateEditScenarios(mutated), "a save that did not succeed keeps the draft");

    mutated = clone(editScenarios);
    mutated.find((s) => s.id === "stale-save-reread-failed").baseRevision = 0;
    throwsAssertion(() => validateEditScenarios(mutated), "revisions start at 1");

    // The named-outcome checks close the two gaps the generic invariants leave: a
    // stale-save-reread-succeeded whose re-read actually found nothing, and one
    // wearing that name on a status that is not a revision conflict at all.
    mutated = clone(editScenarios);
    const rereadFoundNothing = mutated.find((s) => s.id === "stale-save-reread-succeeded");
    rereadFoundNothing.currentRevision = null;
    rereadFoundNothing.canResubmit = false;
    throwsAssertion(
      () => validateEditScenarios(mutated),
      "named outcome: stale-save-reread-succeeded must hold a newer revision, not null",
    );

    mutated = clone(editScenarios);
    const notAConflict = mutated.find((s) => s.id === "stale-save-reread-succeeded");
    notAConflict.putStatus = 400;
    notAConflict.currentRevision = 3;
    notAConflict.canResubmit = false;
    throwsAssertion(
      () => validateEditScenarios(mutated),
      "named outcome: stale-save-reread-succeeded answers 412, not 400",
    );
  });
});