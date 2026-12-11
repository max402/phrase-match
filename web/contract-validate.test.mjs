// Differential test for web/contract-validate.mjs (T-021, review rounds 4–5).
// Runs offline on Node 24 after `npm --prefix contract ci`:
//   node --test web/contract-validate.test.mjs
//
// Ajv (contract/node_modules, test-only) is the reference implementation of
// the checked-in schemas; the browser client's schema-driven validator must
// agree with it on every input. This test:
// 1. asserts the embedded copies in web/schemas.gen.mjs still match the
//    sources — the two schema files, and the inline wireSchemas/EVENT_SCHEMAS
//    of contract/tests/contract.test.mjs (extracted the same way
//    web/generate-schemas.mjs embeds them) — so the differential result
//    transfers to the copies the client actually loads;
// 2. runs every JSON fixture in contract/fixtures through both validators at
//    both roots (card and card content), the cards carried by the wire SSE
//    fixtures through the card root, and — review round 5 — every wire
//    payload of the three SSE fixtures (accepted, preview, complete,
//    lookup_error) and the one-shot wire payloads (lookup request, error
//    envelope, history page) through the wire-schema roots of both
//    implementations;
// 3. runs systematic mutation suites — the round-4 probes among them: a
//    seed card with an extra provider field, supplementary characters at and
//    above the 400-code-point note bound, and years 0000-0099 with real and
//    non-existent leap days; the round-5 probes among them: a complete
//    envelope with an extra field, a lookup_error with an empty message or
//    an HTTP-only code, and a non-UUID accepted requestId — through both and
//    asserts identical accept/reject for every case;
// 4. pins the expected outcome of the round-4 and round-5 probes explicitly,
//    so the two implementations cannot agree on a wrong answer unnoticed;
// 5. pins that unsupported keyword forms (review round 5 nice-to-have: a
//    schema-valued additionalProperties, an unknown format, a non-array
//    required, ...) throw instead of being silently ignored.

import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import AjvModule from "../contract/node_modules/ajv/dist/2020.js";
import addFormatsModule from "../contract/node_modules/ajv-formats/dist/index.js";

import { extractWireSchemas } from "./generate-schemas.mjs";
import {
  CARD_SCHEMA,
  CARD_CONTENT_SCHEMA,
  EVENT_SCHEMAS,
  WIRE_SCHEMAS,
} from "./schemas.gen.mjs";
import {
  validateCard,
  validateCardContent,
  validateEvent,
  validateSchema,
} from "./contract-validate.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const contractDir = path.resolve(here, "..", "contract");
const fixturesDir = path.join(contractDir, "fixtures");

const readJson = (...rel) => JSON.parse(readFileSync(path.join(...rel), "utf8"));
const rt = (value) => JSON.parse(JSON.stringify(value)); // strip undefined, normalize

const Ajv2020 = AjvModule.default ?? AjvModule;
const addFormats = addFormatsModule.default ?? addFormatsModule;

const CONTENT_ID = "https://schema.phrasematch.local/contract/card-content.schema.json";
const CARD_ID = "https://schema.phrasematch.local/contract/card.schema.json";

// Ajv is built from the SOURCE schema files; the client validates with the
// embedded copy. The "copy matches sources" test below bridges the two.
const ajv = new Ajv2020({ strict: true });
addFormats(ajv);
ajv.addSchema(readJson(contractDir, "card-content.schema.json"));
ajv.addSchema(readJson(contractDir, "card.schema.json"));
const ajvCardContent = ajv.getSchema(CONTENT_ID);
const ajvCard = ajv.getSchema(CARD_ID);

// --- Fixtures ----------------------------------------------------------------------

const contentFixtureRels = [
  "seed/dirty-laundry.json",
  "seed/tighten-screws.json",
  "fake/make-mountain.json",
];
const otherFixtureRels = [
  "wire/error.json",
  "wire/history-page.json",
  "wire/lookup-request.json",
];

// The card a wire SSE fixture carries on its complete frame.
function completeCardFromSse(rel) {
  const text = readFileSync(path.join(fixturesDir, rel), "utf8");
  let event = "";
  let card = null;
  for (const line of text.split("\n")) {
    if (line.startsWith("event:")) event = line.slice(6).trim();
    else if (line.startsWith("data:") && event === "complete") {
      card = JSON.parse(line.slice(5)).card;
    }
  }
  assert.ok(card !== null, `${rel} carries a complete frame`);
  return card;
}

const sseFixtures = ["wire/generated.sse", "wire/stored.sse"];

// --- The differential comparison ------------------------------------------------------

// Both validators see their own fresh round-tripped clone; Ajv and this
// validator must return the same boolean for every input.
function agree(rootName, validateMine, validateTheirs, label, value) {
  const mine = validateMine(rt(value));
  const theirs = validateTheirs(rt(value));
  assert.equal(
    mine,
    theirs === true,
    `divergence on ${rootName} — ${label}: mine=${mine}, ajv=${theirs}`
  );
}

function agreeAll(rootName, validateMine, validateTheirs, cases) {
  for (const [label, value] of cases) {
    agree(rootName, validateMine, validateTheirs, label, value);
  }
}

// --- Mutation suites ---------------------------------------------------------------------

const SUPPLEMENTARY_2 = "\u{1F600}\u{1F600}"; // two emoji: 2 code points, 4 UTF-16 units

// Mutations of a CardContent document. Every case is a function of a fresh
// clone, so each mutation isolates one contract rule. The suite covers each
// keyword of card-content.schema.json, including the round-4 code-point
// bounds (a 400-code-point meaning with supplementary characters is valid;
// 401 is not).
function contentMutations(v0) {
  const cases = [];
  const add = (label, fn) => cases.push([label, fn(rt(v0))]);

  // Root: required fields and the closed shape.
  add("delete source", (v) => (delete v.source, v));
  add("delete meaning", (v) => (delete v.meaning, v));
  add("delete targets", (v) => (delete v.targets, v));
  add("delete usageNotes", (v) => (delete v.usageNotes, v));
  add("delete origin", (v) => (delete v.origin, v));
  add("extra top-level property", (v) => (v.extra = 1, v));

  // source: closed object, const language, phrase bounds.
  add("source: delete phrase", (v) => (delete v.source.phrase, v));
  add("source: delete language", (v) => (delete v.source.language, v));
  add("source: extra property", (v) => (v.source.extra = 1, v));
  add("source: empty phrase", (v) => (v.source.phrase = "", v));
  add("source: phrase above maxLength", (v) => (v.source.phrase = "x".repeat(161), v));
  add("source: language en", (v) => (v.source.language = "en", v));
  add("source: phrase is a number", (v) => (v.source.phrase = 42, v));

  // meaning: note bounds in code points (review round 4).
  add("meaning: empty", (v) => (v.meaning = "", v));
  add("meaning: 401 code points", (v) => (v.meaning = "x".repeat(401), v));
  add("meaning: 400 code points with supplementary", (v) => {
    v.meaning = "x".repeat(398) + SUPPLEMENTARY_2;
    return v;
  });
  add("meaning: 401 code points with supplementary", (v) => {
    v.meaning = "x".repeat(399) + SUPPLEMENTARY_2;
    return v;
  });
  add("meaning: null", (v) => (v.meaning = null, v));
  add("meaning: number", (v) => (v.meaning = 42, v));

  // targets: exactly two, de then en, closed objects.
  add("targets: only de", (v) => (v.targets = [v.targets[0]], v));
  add("targets: three items", (v) => (v.targets = [...v.targets, rt(v.targets[0])], v));
  add("targets: reversed order", (v) => (v.targets = [v.targets[1], v.targets[0]], v));
  add("targets: object instead of array", (v) => (v.targets = {}, v));
  add("targets: empty array", (v) => (v.targets = [], v));
  add("target: delete language", (v) => (delete v.targets[0].language, v));
  add("target: delete variants", (v) => (delete v.targets[0].variants, v));
  add("target: delete warnings", (v) => (delete v.targets[0].warnings, v));
  add("target: extra property", (v) => (v.targets[0].extra = 1, v));
  add("target: language fr", (v) => (v.targets[0].language = "fr", v));
  add("target: no variants", (v) => (v.targets[0].variants = [], v));
  add("target: four variants", (v) => {
    v.targets[0].variants = [0, 1, 2, 3].map(() => rt(v.targets[0].variants[0]));
    return v;
  });
  add("target: four warnings", (v) => {
    const warning = v.targets[0].warnings[0];
    v.targets[0].warnings = [0, 1, 2, 3].map(() => rt(warning));
    return v;
  });

  // variants: closed object with four required note/phrase fields.
  add("variant: delete phrase", (v) => (delete v.targets[0].variants[0].phrase, v));
  add("variant: delete register", (v) => (delete v.targets[0].variants[0].register, v));
  add("variant: delete closenessNote", (v) => (delete v.targets[0].variants[0].closenessNote, v));
  add("variant: delete example", (v) => (delete v.targets[0].variants[0].example, v));
  add("variant: extra property", (v) => (v.targets[0].variants[0].extra = 1, v));
  add("variant: empty register", (v) => (v.targets[0].variants[0].register = "", v));
  add("variant: register above maxLength", (v) => (v.targets[0].variants[0].register = "x".repeat(61), v));
  add("variant: closenessNote above maxLength", (v) => (v.targets[0].variants[0].closenessNote = "x".repeat(401), v));
  add("variant: empty example", (v) => (v.targets[0].variants[0].example = "", v));
  add("variant: example at the 400-code-point bound", (v) => {
    v.targets[0].variants[0].example = "x".repeat(398) + SUPPLEMENTARY_2;
    return v;
  });

  // warnings: closed object.
  add("warning: delete phrase", (v) => (delete v.targets[0].warnings[0].phrase, v));
  add("warning: delete note", (v) => (delete v.targets[0].warnings[0].note, v));
  add("warning: extra property", (v) => (v.targets[0].warnings[0].extra = 1, v));
  add("warning: empty note", (v) => (v.targets[0].warnings[0].note = "", v));

  // usageNotes: an array of note strings, at most four.
  add("usageNotes: string instead of array", (v) => (v.usageNotes = "none", v));
  add("usageNotes: five notes", (v) => (v.usageNotes = ["a", "b", "c", "d", "e"], v));
  add("usageNotes: empty note", (v) => (v.usageNotes = [""], v));
  add("usageNotes: number element", (v) => (v.usageNotes = [42], v));
  add("usageNotes: note at the 400-code-point bound", (v) => {
    v.usageNotes = ["x".repeat(398) + SUPPLEMENTARY_2];
    return v;
  });
  add("usageNotes: empty array", (v) => (v.usageNotes = [], v));

  // origin: closed object, enum status, note bounds.
  add("origin: delete status", (v) => (delete v.origin.status, v));
  add("origin: delete note", (v) => (delete v.origin.note, v));
  add("origin: status outside the enum", (v) => (v.origin.status = "legend", v));
  add("origin: status is a number", (v) => (v.origin.status = 42, v));
  add("origin: extra property", (v) => (v.origin.extra = 1, v));
  add("origin: empty note", (v) => (v.origin.note = "", v));

  return cases;
}

// A wire-valid Card envelope around the make-mountain content, mirroring the
// card the wire SSE fixtures carry.
function cardBase() {
  return {
    id: "3f9b1c7d-2a64-4e5f-9c8b-7a0d1e2f3c45",
    revision: 1,
    updatedAt: "2026-12-11T10:05:00.412377Z",
    provenance: {
      origin: "generated",
      provider: "fake",
      model: "fake-deterministic",
      promptVersion: "poc-1",
    },
    content: rt(readJson(fixturesDir, "fake", "make-mountain.json")),
  };
}

// Mutations of the Card envelope: every keyword of card.schema.json, plus
// the round-4 probes (seed provenance with a provider field, low-year leap
// days, century non-leap years).
function cardMutations() {
  const cases = [];
  const add = (label, fn) => cases.push([label, fn(rt(cardBase()))]);

  add("delete id", (v) => (delete v.id, v));
  add("delete revision", (v) => (delete v.revision, v));
  add("delete updatedAt", (v) => (delete v.updatedAt, v));
  add("delete provenance", (v) => (delete v.provenance, v));
  add("delete content", (v) => (delete v.content, v));
  add("extra top-level property", (v) => (v.extra = 1, v));

  // id: UUID pattern.
  add("id: empty", (v) => (v.id = "", v));
  add("id: not a uuid", (v) => (v.id = "not-a-uuid", v));
  add("id: number", (v) => (v.id = 42, v));
  add("id: null", (v) => (v.id = null, v));
  add("id: uppercase hex", (v) => (v.id = "3F9B1C7D-2A64-4E5F-9C8B-7A0D1E2F3C45", v));

  // revision: positive integer.
  add("revision: zero", (v) => (v.revision = 0, v));
  add("revision: negative", (v) => (v.revision = -3, v));
  add("revision: fractional", (v) => (v.revision = 1.5, v));
  add("revision: string", (v) => (v.revision = "1", v));
  add("revision: null", (v) => (v.revision = null, v));

  // updatedAt: the canonical UTC shape plus real-calendar validity,
  // including years 0000-0099 (review round 4).
  const invalidStamps = [
    "",
    "2026-12-11",
    "2026-12-11T10:05:00",
    "2026-12-11T10:05:00+00:00",
    "2026-12-11t10:05:00z",
    "2026-12-11T10:05:00.Z",
    "2026-12-11T10:05:00.1234567890Z", // fraction finer than a nanosecond
    "2026-12-11T25:05:00Z",
    "2026-13-01T00:00:00Z",
    "2026-02-30T00:00:00Z",
    "2026-02-31T00:00:00Z",
    "2026-04-31T00:00:00Z",
    "2026-11-31T00:00:00Z",
    "2027-02-29T00:00:00Z",
    "0099-02-29T00:00:00Z", // not a leap year
    "0100-02-29T00:00:00Z", // century non-leap year
    "1900-02-29T00:00:00Z",
    "0096-02-30T00:00:00Z", // leap year, but Feb 30 does not exist
  ];
  for (const stamp of invalidStamps) {
    add(`updatedAt: ${JSON.stringify(stamp)}`, (v) => (v.updatedAt = stamp, v));
  }
  add("updatedAt: number", (v) => (v.updatedAt = 42, v));
  add("updatedAt: null", (v) => (v.updatedAt = null, v));

  const validStamps = [
    "2026-12-11T10:05:00Z",
    "2026-12-11T10:05:00.123456789Z",
    "2026-12-11T09:00:00.500000000Z",
    "2024-02-29T00:00:00Z",
    "0096-02-29T00:00:00Z", // real leap day, year < 100 (Date.UTC adds 1900)
    "0004-02-29T00:00:00Z",
    "0000-02-29T00:00:00Z", // year 0 is a leap year (divisible by 400)
    "2028-02-29T00:00:00.5Z",
  ];
  for (const stamp of validStamps) {
    add(`updatedAt valid: ${JSON.stringify(stamp)}`, (v) => (v.updatedAt = stamp, v));
  }

  // provenance: oneOf seed | fully-specified generated, both closed.
  const generated = { origin: "generated", provider: "p", model: "m", promptVersion: "v" };
  add("provenance: seed only", (v) => (v.provenance = { origin: "seed" }, v));
  add("provenance: seed with provider (round-4 probe)", (v) => (v.provenance = { origin: "seed", provider: "p" }, v));
  add("provenance: seed with extra property", (v) => (v.provenance = { origin: "seed", extra: 1 }, v));
  add("provenance: generated missing provider fields", (v) => (v.provenance = { origin: "generated" }, v));
  add("provenance: generated missing promptVersion", (v) => (v.provenance = { origin: "generated", provider: "p", model: "m" }, v));
  add("provenance: generated with extra property", (v) => (v.provenance = { ...generated, extra: true }, v));
  add("provenance: generated empty provider", (v) => (v.provenance = { ...generated, provider: "" }, v));
  add("provenance: generated provider above maxLength", (v) => (v.provenance = { ...generated, provider: "x".repeat(121) }, v));
  add("provenance: generated provider at maxLength", (v) => (v.provenance = { ...generated, provider: "x".repeat(120) }, v));
  add("provenance: generated promptVersion above maxLength", (v) => (v.provenance = { ...generated, promptVersion: "x".repeat(61) }, v));
  add("provenance: origin outside the contract", (v) => (v.provenance = { origin: "cached" }, v));
  add("provenance: origin is a number", (v) => (v.provenance = { origin: 42 }, v));
  add("provenance: null", (v) => (v.provenance = null, v));
  add("provenance: string", (v) => (v.provenance = "seed", v));

  // content: the closed CardContent shape, spot-checked at the envelope level.
  add("content: empty object", (v) => (v.content = {}, v));
  add("content: null", (v) => (v.content = null, v));
  add("content: seed content as card content", (v) => {
    v.content = { ...v.content, extra: "x" };
    return v;
  });

  return cases;
}

const nonObjectValues = [
  ["null", null],
  ["number", 42],
  ["string", "x"],
  ["array", [1, 2]],
  ["boolean", true],
];

// --- Tests -------------------------------------------------------------------------------

describe("embedded schemas match the checked-in sources", () => {
  it("CARD_SCHEMA equals contract/card.schema.json", () => {
    assert.deepEqual(CARD_SCHEMA, readJson(contractDir, "card.schema.json"));
  });

  it("CARD_CONTENT_SCHEMA equals contract/card-content.schema.json", () => {
    assert.deepEqual(CARD_CONTENT_SCHEMA, readJson(contractDir, "card-content.schema.json"));
  });
});

describe("differential validation against Ajv", () => {
  it("every JSON fixture agrees at both roots", () => {
    for (const rel of [...contentFixtureRels, ...otherFixtureRels]) {
      const value = readJson(fixturesDir, rel);
      agree("card", validateCard, (v) => ajvCard(v), `${rel} as card`, value);
      agree("content", validateCardContent, (v) => ajvCardContent(v), `${rel} as content`, value);
    }
  });

  it("the cards carried by the wire SSE fixtures agree", () => {
    for (const rel of sseFixtures) {
      const card = completeCardFromSse(rel);
      agree("card", validateCard, (v) => ajvCard(v), `${rel} complete card`, card);
      agree("content", validateCardContent, (v) => ajvCardContent(v), `${rel} card as content`, card);
    }
  });

  it("content mutations of every fixture agree", () => {
    for (const rel of contentFixtureRels) {
      const fixture = readJson(fixturesDir, rel);
      agreeAll("content", validateCardContent, (v) => ajvCardContent(v), contentMutations(fixture));
    }
  });

  it("card envelope mutations agree", () => {
    agreeAll("card", validateCard, (v) => ajvCard(v), cardMutations());
  });

  it("non-object inputs agree at both roots", () => {
    for (const [label, value] of nonObjectValues) {
      agree("card", validateCard, (v) => ajvCard(v), `non-object ${label}`, value);
      agree("content", validateCardContent, (v) => ajvCardContent(v), `non-object ${label}`, value);
    }
  });
});

describe("round-4 probe outcomes are pinned explicitly", () => {
  // Agreement with Ajv proves the interpreter is faithful; these assertions
  // prove the expected side of each round-4 probe is the one both take.
  const card = cardBase();
  const content = card.content;

  it("the fixtures are valid as shipped", () => {
    assert.equal(validateCard(card), true, "the wire card passes card.schema.json");
    for (const rel of contentFixtureRels) {
      assert.equal(validateCardContent(rt(readJson(fixturesDir, rel))), true, rel);
    }
  });

  it("a seed card with a provider field is rejected (closed provenance)", () => {
    const probe = { ...card, provenance: { origin: "seed", provider: "fake" } };
    assert.equal(validateCard(probe), false);
    assert.equal(ajvCard(rt(probe)), false);
  });

  it("extra nested properties are rejected at every level", () => {
    const probes = [
      { ...card, extra: 1 },
      { ...card, content: { ...content, extra: 1 } },
      { ...card, content: { ...content, source: { ...content.source, extra: 1 } } },
      {
        ...card,
        content: {
          ...content,
          targets: [{ ...content.targets[0], extra: 1 }, content.targets[1]],
        },
      },
    ];
    for (const probe of probes) {
      assert.equal(validateCard(probe), false, JSON.stringify(probe).slice(0, 80));
      assert.equal(ajvCard(rt(probe)), false);
    }
  });

  it("400 code points of meaning with supplementary characters fit; 401 do not", () => {
    const atLimit = "x".repeat(398) + SUPPLEMENTARY_2;
    const aboveLimit = "x".repeat(399) + SUPPLEMENTARY_2;
    assert.equal([...atLimit].length, 400);
    assert.ok(atLimit.length > 400, "the UTF-16 length exceeds the bound");
    assert.equal(validateCard({ ...card, content: { ...content, meaning: atLimit } }), true);
    assert.equal(validateCard({ ...card, content: { ...content, meaning: aboveLimit } }), false);
    assert.equal(ajvCard(rt({ ...card, content: { ...content, meaning: atLimit } })), true);
    assert.equal(ajvCard(rt({ ...card, content: { ...content, meaning: aboveLimit } })), false);
  });

  it("years 0000-0099 validate against the real calendar", () => {
    assert.equal(validateCard({ ...card, updatedAt: "0096-02-29T00:00:00Z" }), true);
    assert.equal(validateCard({ ...card, updatedAt: "0000-02-29T00:00:00Z" }), true);
    assert.equal(validateCard({ ...card, updatedAt: "0099-02-29T00:00:00Z" }), false);
    assert.equal(validateCard({ ...card, updatedAt: "0100-02-29T00:00:00Z" }), false);
    assert.equal(ajvCard(rt({ ...card, updatedAt: "0096-02-29T00:00:00Z" })), true);
    assert.equal(ajvCard(rt({ ...card, updatedAt: "0099-02-29T00:00:00Z" })), false);
  });
});

// --- Wire event schemas (review round 5) ----------------------------------------------

// The authoritative source of the event envelopes is the inline wireSchemas
// object of contract/tests/contract.test.mjs — the schemas the contract
// tests compile with Ajv. web/generate-schemas.mjs extracts them with
// extractWireSchemas() and embeds them; the tests below assert the embedded
// copies still equal the source, then run the differential against Ajv
// compiled from the source.
const contractTestSource = readFileSync(
  path.join(contractDir, "tests", "contract.test.mjs"),
  "utf8"
);
const { wireSchemas: sourceWireSchemas, EVENT_SCHEMAS: sourceEventSchemas } =
  extractWireSchemas(contractTestSource);

// Ajv validators for the extracted wire schemas, on the same instance that
// already has card.schema.json and card-content.schema.json registered by
// $id, so the $refs inside the wire schemas resolve offline.
const ajvWire = Object.fromEntries(
  Object.entries(sourceWireSchemas).map(([name, schema]) => [name, ajv.compile(schema)])
);

// The wire roots the client validates SSE event payloads through.
const wireRootFor = (name) => (value) => validateSchema(WIRE_SCHEMAS[name], value);
const eventRootFor = (name) => (value) => validateEvent(name, value);

// Every frame of one wire SSE fixture as {event, dataJson}. The fixtures
// carry exactly one data: line per frame (contract.test.mjs pins that).
function framesFromSse(rel) {
  const text = readFileSync(path.join(fixturesDir, rel), "utf8");
  const frames = [];
  let event = "";
  for (const line of text.split("\n")) {
    if (line.startsWith("event:")) event = line.slice("event:".length).trim();
    else if (line.startsWith("data:") && event !== "") {
      frames.push({ event, dataJson: JSON.parse(line.slice("data:".length)) });
    }
  }
  assert.ok(frames.length > 0, `${rel} carries at least one frame`);
  return frames;
}

const generatedFrames = framesFromSse("wire/generated.sse");
const storedFrames = framesFromSse("wire/stored.sse");
const errorFrames = framesFromSse("wire/error.sse");
const frameOf = (frames, event) => {
  const frame = frames.find((f) => f.event === event);
  assert.ok(frame !== undefined, `the fixture carries a ${event} frame`);
  return frame.dataJson;
};

const previewFixture = frameOf(generatedFrames, "preview");
const completeFixture = frameOf(generatedFrames, "complete");
const storedCompleteFixture = frameOf(storedFrames, "complete");
const lookupErrorFixture = frameOf(errorFrames, "lookup_error");
const envelopeErrorFixture = readJson(fixturesDir, "wire", "error.json");
const lookupRequestFixture = readJson(fixturesDir, "wire", "lookup-request.json");
const historyPageFixture = readJson(fixturesDir, "wire", "history-page.json");

// Mutations of every wire schema root, including the round-5 probes: the
// closed complete envelope with an extra field, the lookup_error with an
// empty message or an HTTP-only code, and a non-UUID accepted requestId.
function wireMutations() {
  const cases = [];
  const add = (root, label, value) => cases.push([root, label, value]);

  // accepted: {requestId} UUID, closed.
  const acceptedBase = { requestId: "0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f" };
  add("accepted", "requestId missing", {});
  add("accepted", "requestId empty", { requestId: "" });
  add("accepted", "requestId is the placeholder r", { requestId: "r" });
  add("accepted", "requestId one hex digit short", { requestId: "0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6" });
  add("accepted", "requestId is a number", { requestId: 42 });
  add("accepted", "requestId null", { requestId: null });
  add("accepted", "extra field", { ...acceptedBase, extra: 1 });

  // preview: {meaning, language, variant}, closed, §3 field types.
  add("preview", "meaning missing", { language: "de", variant: previewFixture.variant });
  add("preview", "language missing", { meaning: previewFixture.meaning, variant: previewFixture.variant });
  add("preview", "variant missing", { meaning: previewFixture.meaning, language: "de" });
  add("preview", "language fr", { ...previewFixture, language: "fr" });
  add("preview", "language is a number", { ...previewFixture, language: 42 });
  add("preview", "extra field", { ...previewFixture, extra: 1 });
  add("preview", "meaning empty", { ...previewFixture, meaning: "" });
  add("preview", "meaning above 400 code points", { ...previewFixture, meaning: "x".repeat(401) });
  add("preview", "variant without example", {
    ...previewFixture,
    variant: { ...previewFixture.variant, example: undefined },
  });
  add("preview", "variant extra field", {
    ...previewFixture,
    variant: { ...previewFixture.variant, extra: 1 },
  });
  add("preview", "variant phrase empty", {
    ...previewFixture,
    variant: { ...previewFixture.variant, phrase: "" },
  });

  // complete: closed {card, servedFrom}; the round-5 probe is the extra field.
  add("complete", "card missing", { servedFrom: "stored" });
  add("complete", "servedFrom missing", { card: completeFixture.card });
  add("complete", "extra field (round-5 probe)", { ...completeFixture, extra: true });
  add("complete", "second envelope field", { ...completeFixture, requestId: acceptedBase.requestId });
  add("complete", "servedFrom cached", { ...completeFixture, servedFrom: "cached" });
  add("complete", "servedFrom null", { ...completeFixture, servedFrom: null });
  add("complete", "card empty object", { card: {}, servedFrom: "stored" });
  add("complete", "card is an array", { card: [1, 2], servedFrom: "stored" });
  add("complete", "card seed with provider", {
    card: { ...completeFixture.card, provenance: { origin: "seed", provider: "p" } },
    servedFrom: "stored",
  });
  add("complete", "card extra field", {
    card: { ...completeFixture.card, extra: 1 },
    servedFrom: "generated",
  });
  add("complete", "card updatedAt numeric offset", {
    card: { ...completeFixture.card, updatedAt: "2026-12-11T10:05:00+00:00" },
    servedFrom: "stored",
  });
  add("complete", "stored hit shape", { card: storedCompleteFixture.card, servedFrom: "stored" });

  // lookupError: closed {code, message, retryable}; the round-5 probes are
  // the empty message, the HTTP-only codes and the extra field.
  const errorBase = { code: "busy", message: "Slow down.", retryable: true };
  add("lookupError", "bare object", {});
  add("lookupError", "code missing", { message: "Slow down.", retryable: true });
  add("lookupError", "message missing", { code: "busy", retryable: true });
  add("lookupError", "retryable missing", { code: "busy", message: "Slow down." });
  add("lookupError", "empty message (round-5 probe)", { ...errorBase, message: "" });
  add("lookupError", "message at the 500-char bound", { ...errorBase, message: "x".repeat(500) });
  add("lookupError", "message above the 500-char bound", { ...errorBase, message: "x".repeat(501) });
  for (const code of [
    "invalid_request",
    "forbidden_origin",
    "not_found",
    "stale_revision",
    "payload_too_large",
    "unsupported_media_type",
    "precondition_required",
    "internal_error",
  ]) {
    add("lookupError", `HTTP-only code ${code} (round-5 probe)`, { ...errorBase, code });
  }
  for (const code of [
    "unsupported_phrase",
    "invalid_provider_output",
    "lookup_in_progress",
    "busy",
    "provider_timeout",
    "provider_unavailable",
    "storage_failure",
  ]) {
    add("lookupError", `stream code ${code}`, { ...errorBase, code });
  }
  add("lookupError", "extra field (round-5 probe)", { ...errorBase, status: 503 });
  add("lookupError", "retryable is a string", { ...errorBase, retryable: "yes" });
  add("lookupError", "code is a number", { ...errorBase, code: 503 });
  add("lookupError", "message is a number", { ...errorBase, message: 503 });
  add("lookupError", "fixture shape", { ...lookupErrorFixture });

  // envelopeError: the pre-stream codes; the stream-only codes are the probe.
  add("envelopeError", "stream-only code unsupported_phrase", { ...envelopeErrorFixture, code: "unsupported_phrase" });
  add("envelopeError", "stream-only code provider_timeout", { ...envelopeErrorFixture, code: "provider_timeout" });
  add("envelopeError", "empty message", { ...envelopeErrorFixture, message: "" });
  add("envelopeError", "retryable missing", (({ retryable, ...rest }) => rest)(envelopeErrorFixture));
  add("envelopeError", "extra field", { ...envelopeErrorFixture, extra: 1 });

  // lookupRequest: the fixed POST body.
  add("lookupRequest", "phrase empty", { ...lookupRequestFixture, phrase: "" });
  add("lookupRequest", "phrase 161 code points", { ...lookupRequestFixture, phrase: "x".repeat(161) });
  add("lookupRequest", "phrase missing", (({ phrase, ...rest }) => rest)(lookupRequestFixture));
  add("lookupRequest", "sourceLanguage de", { ...lookupRequestFixture, sourceLanguage: "de" });
  add("lookupRequest", "target order swapped", { ...lookupRequestFixture, targetLanguages: ["en", "de"] });
  add("lookupRequest", "three targets", { ...lookupRequestFixture, targetLanguages: ["de", "en", "fr"] });
  add("lookupRequest", "extra field", { ...lookupRequestFixture, sense: "literal" });

  // historyPage: decimal-string ids and the shared UTC def.
  const withItem = (mutate) => {
    const page = rt(historyPageFixture);
    mutate(page);
    return page;
  };
  add("historyPage", "items missing", { nextBefore: "1" });
  add("historyPage", "nextBefore missing", { items: historyPageFixture.items });
  add("historyPage", "numeric id", withItem((p) => (p.items[0].id = 42)));
  add("historyPage", "non-decimal id", withItem((p) => (p.items[0].id = "abc")));
  add("historyPage", "item extra field", withItem((p) => (p.items[0].extra = 1)));
  add("historyPage", "extra top-level field", { ...historyPageFixture, extra: 1 });
  add("historyPage", "lookedUpAt numeric offset", withItem((p) => (p.items[0].lookedUpAt = "2026-12-11T10:06:12+00:00")));
  add("historyPage", "lookedUpAt lowercase z", withItem((p) => (p.items[0].lookedUpAt = "2026-12-11t10:06:12.089154z")));
  add("historyPage", "nextBefore is a number", { ...historyPageFixture, nextBefore: 7 });
  add("historyPage", "empty items with a null cursor", { items: [], nextBefore: null });

  return cases;
}

describe("embedded wire schemas match the contract test source", () => {
  it("WIRE_SCHEMAS equals the wireSchemas extracted from contract.test.mjs", () => {
    assert.deepEqual(WIRE_SCHEMAS, sourceWireSchemas);
  });

  it("EVENT_SCHEMAS equals the EVENT_SCHEMAS extracted from contract.test.mjs", () => {
    assert.deepEqual(EVENT_SCHEMAS, sourceEventSchemas);
  });

  it("the extraction covers every contract event name", () => {
    assert.deepEqual(Object.keys(sourceEventSchemas).sort(), [
      "accepted",
      "complete",
      "lookup_error",
      "preview",
    ]);
    for (const key of Object.values(sourceEventSchemas)) {
      assert.ok(sourceWireSchemas[key] !== undefined, `${key} has a wire schema`);
    }
  });
});

describe("differential validation of the wire schemas against Ajv", () => {
  it("the one-shot wire fixtures agree at their roots", () => {
    agree("lookupRequest", wireRootFor("lookupRequest"), (v) => ajvWire.lookupRequest(v), "lookup-request.json", lookupRequestFixture);
    agree("envelopeError", wireRootFor("envelopeError"), (v) => ajvWire.envelopeError(v), "error.json", envelopeErrorFixture);
    agree("historyPage", wireRootFor("historyPage"), (v) => ajvWire.historyPage(v), "history-page.json", historyPageFixture);
  });

  it("every SSE fixture frame agrees with Ajv at its event root", () => {
    for (const [rel, frames] of [
      ["wire/generated.sse", generatedFrames],
      ["wire/stored.sse", storedFrames],
      ["wire/error.sse", errorFrames],
    ]) {
      for (const frame of frames) {
        const key = sourceEventSchemas[frame.event];
        assert.ok(key !== undefined, `${rel} frame ${frame.event} has a contract schema`);
        // validateEvent (what the client calls) and the raw wire root must
        // both agree with Ajv compiled from the contract test source.
        agree(`${rel} ${frame.event} via validateEvent`, eventRootFor(frame.event), (v) => ajvWire[key](v), `${rel} ${frame.event}`, frame.dataJson);
        agree(`${rel} ${frame.event} via validateSchema`, wireRootFor(key), (v) => ajvWire[key](v), `${rel} ${frame.event}`, frame.dataJson);
      }
    }
  });

  it("wire-schema mutations agree with Ajv", () => {
    // The four event roots go through validateEvent — the exact entry point
    // the client calls — and the remaining roots through validateSchema.
    const eventForRoot = new Map(
      Object.entries(EVENT_SCHEMAS).map(([name, key]) => [key, name])
    );
    for (const [root, label, value] of wireMutations()) {
      const eventName = eventForRoot.get(root);
      const mine = eventName === undefined ? wireRootFor(root) : eventRootFor(eventName);
      agree(root, mine, (v) => ajvWire[root](v), label, value);
    }
  });

  it("non-object inputs agree at every wire root", () => {
    for (const root of Object.keys(sourceWireSchemas)) {
      for (const [label, value] of nonObjectValues) {
        agree(root, wireRootFor(root), (v) => ajvWire[root](v), `non-object ${label}`, value);
      }
    }
  });
});

describe("round-5 probe outcomes are pinned explicitly", () => {
  // Agreement with Ajv proves the interpreter is faithful; these assertions
  // prove the expected side of each round-5 probe is the one both take.
  const completeProbeRoot = wireRootFor("complete");
  const lookupErrorProbeRoot = wireRootFor("lookupError");

  it("the fixture event payloads are valid as shipped", () => {
    assert.equal(eventRootFor("accepted")(frameOf(generatedFrames, "accepted")), true);
    assert.equal(eventRootFor("preview")(previewFixture), true);
    assert.equal(eventRootFor("complete")(completeFixture), true);
    assert.equal(eventRootFor("complete")(storedCompleteFixture), true);
    assert.equal(eventRootFor("lookup_error")(lookupErrorFixture), true);
    assert.equal(ajvWire.accepted(rt(frameOf(generatedFrames, "accepted"))), true);
    assert.equal(ajvWire.preview(rt(previewFixture)), true);
    assert.equal(ajvWire.complete(rt(completeFixture)), true);
    assert.equal(ajvWire.complete(rt(storedCompleteFixture)), true);
    assert.equal(ajvWire.lookupError(rt(lookupErrorFixture)), true);
  });

  it("a complete envelope with an extra field is rejected", () => {
    const probe = { ...completeFixture, extra: true };
    assert.equal(completeProbeRoot(probe), false);
    assert.equal(ajvWire.complete(rt(probe)), false);
  });

  it("a lookup_error with an empty message is rejected", () => {
    const probe = { code: "busy", message: "", retryable: true };
    assert.equal(lookupErrorProbeRoot(probe), false);
    assert.equal(ajvWire.lookupError(rt(probe)), false);
  });

  it("a lookup_error with the HTTP-only code invalid_request is rejected", () => {
    const probe = { code: "invalid_request", message: "Slow down.", retryable: true };
    assert.equal(lookupErrorProbeRoot(probe), false);
    assert.equal(ajvWire.lookupError(rt(probe)), false);
    // The shared code busy is a stream code and stays valid.
    assert.equal(lookupErrorProbeRoot({ code: "busy", message: "Slow down.", retryable: true }), true);
  });

  it("an accepted requestId that is not a UUID is rejected", () => {
    const probe = { requestId: "r" };
    assert.equal(eventRootFor("accepted")(probe), false);
    assert.equal(ajvWire.accepted(rt(probe)), false);
  });

  it("a preview with a language outside the contract is rejected", () => {
    const probe = { ...previewFixture, language: "fr" };
    assert.equal(eventRootFor("preview")(probe), false);
    assert.equal(ajvWire.preview(rt(probe)), false);
  });
});

// --- Keyword forms (review round 5 nice-to-have) ---------------------------------------

describe("unsupported keyword forms fail loudly", () => {
  const expectThrow = (schema, label) => {
    assert.throws(() => validateSchema(schema, {}), /contract-validate/, label);
  };

  it("a schema-valued additionalProperties throws", () => {
    expectThrow({ type: "object", additionalProperties: { type: "string" } }, "schema-valued additionalProperties");
    expectThrow({ type: "object", properties: { a: { type: "string" } }, additionalProperties: {} }, "empty schema additionalProperties");
  });

  it("an unknown format throws", () => {
    expectThrow({ type: "string", format: "email" }, "format email");
    expectThrow({ type: "string", format: 42 }, "non-string format");
  });

  it("container-shaped keywords in the wrong shape throw", () => {
    expectThrow({ type: "object", required: "id" }, "non-array required");
    expectThrow({ enum: "de" }, "non-array enum");
    expectThrow({ type: "array", items: "x" }, "non-boolean non-object items");
    expectThrow({ type: "array", prefixItems: {} }, "non-array prefixItems");
    expectThrow({ allOf: {} }, "non-array allOf");
    expectThrow({ oneOf: 5 }, "non-array oneOf");
    expectThrow({ properties: [] }, "non-object properties");
    expectThrow({ $defs: [] }, "non-object $defs");
  });

  it("scalar keywords in the wrong shape throw", () => {
    expectThrow({ $ref: 5 }, "non-string $ref");
    expectThrow({ type: 5 }, "non-string type");
    expectThrow({ type: [5] }, "non-string type entry");
    expectThrow({ type: "string", minLength: "1" }, "non-number minLength");
    expectThrow({ type: "string", maxLength: null }, "non-number maxLength");
    expectThrow({ type: "number", minimum: "0" }, "non-number minimum");
    expectThrow({ type: "string", pattern: 5 }, "non-string pattern");
    expectThrow({ type: "array", minItems: "2" }, "non-number minItems");
  });

  it("the supported forms do not throw", () => {
    assert.equal(validateSchema({ type: "object", additionalProperties: true }, { a: 1 }), true);
    assert.equal(validateSchema({ type: "object", additionalProperties: false }, { a: 1 }), false);
    assert.equal(validateSchema({ type: "object", additionalProperties: false }, {}), true);
    assert.equal(validateSchema({ type: "array", items: true }, [1, "x"]), true);
    assert.equal(validateSchema({ type: "array", items: false }, [1]), false);
    assert.equal(validateSchema({ type: "array", items: { type: "string" } }, ["a", 2]), false);
    assert.equal(validateSchema({ type: ["string", "null"] }, null), true);
    assert.equal(validateSchema({ type: "string", format: "date-time" }, "2026-12-11T09:00:00Z"), true);
    assert.equal(validateSchema({ const: { a: 1 } }, { a: 1 }), true);
    assert.equal(validateSchema({ enum: ["de", "en"] }, "de"), true);
  });
});