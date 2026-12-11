// Contract tests for the shared PhraseMatch wire contract (docs/plan/poc-plan.md §3–§4, §8).
//
// Runs offline with `npm --prefix contract test` on Node 24:
// - Ajv runs synchronously with both schemas registered by $id, so nothing is
//   resolved over the network; an unresolvable $ref fails compilation outright.
// - No database and no model API key are involved: only these files are read.

import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import AjvModule from "ajv/dist/2020.js";
import addFormatsModule from "ajv-formats";

const Ajv2020 = AjvModule.default ?? AjvModule;
const addFormats = addFormatsModule.default ?? addFormatsModule;

const here = path.dirname(fileURLToPath(import.meta.url));
const contractDir = path.resolve(here, "..");

const readJson = (rel) => JSON.parse(readFileSync(path.join(contractDir, rel), "utf8"));
const readText = (rel) => readFileSync(path.join(contractDir, rel), "utf8");

const CONTENT_ID = "https://schema.phrasematch.local/contract/card-content.schema.json";
const CARD_ID = "https://schema.phrasematch.local/contract/card.schema.json";

const contentSchema = readJson("card-content.schema.json");
const cardSchema = readJson("card.schema.json");

// Synchronous Ajv: no fetch, no $ref resolution over the network. Both schema
// documents are registered by their $id before any inline schema is compiled,
// so the relative $ref inside card.schema.json resolves to the registered copy.
const ajv = new Ajv2020({ strict: true });
addFormats(ajv);
ajv.addSchema(contentSchema);
ajv.addSchema(cardSchema);

// Ajv 8.20 removed getValidator(); getSchema(ref) returns the compiled
// validate function for a schema registered by $id.
const validateCardContent = ajv.getSchema(CONTENT_ID);
const validateCard = ajv.getSchema(CARD_ID);

const UUID_PATTERN = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$";
const DECIMAL_PATTERN = "^[0-9]+$";
const noteRef = { $ref: `${CONTENT_ID}#/$defs/note` };
const variantRef = { $ref: `${CONTENT_ID}#/$defs/variant` };
const uuidString = { type: "string", pattern: UUID_PATTERN };
const decimalString = { type: "string", pattern: DECIMAL_PATTERN };

// Event and wire payload shapes are inline here rather than extra schema files:
// poc-plan §4 defines them in prose; card.schema.json and card-content.schema.json
// are the only published schema documents.
const wireSchemas = {
  lookupRequest: {
    type: "object",
    additionalProperties: false,
    required: ["phrase", "sourceLanguage", "targetLanguages"],
    properties: {
      phrase: { type: "string", minLength: 1, maxLength: 160 },
      sourceLanguage: { type: "string", const: "ru" },
      targetLanguages: {
        type: "array",
        minItems: 2,
        prefixItems: [
          { type: "string", const: "de" },
          { type: "string", const: "en" },
        ],
        items: false,
      },
    },
  },
  accepted: {
    type: "object",
    additionalProperties: false,
    required: ["requestId"],
    properties: { requestId: uuidString },
  },
  preview: {
    type: "object",
    additionalProperties: false,
    required: ["meaning", "language", "variant"],
    properties: {
      meaning: noteRef,
      language: { type: "string", enum: ["de", "en"] },
      variant: variantRef,
    },
  },
  complete: {
    type: "object",
    additionalProperties: false,
    required: ["card", "servedFrom"],
    properties: {
      card: { $ref: CARD_ID },
      servedFrom: { type: "string", enum: ["stored", "generated"] },
    },
  },
  lookupError: {
    type: "object",
    additionalProperties: false,
    required: ["code", "message", "retryable"],
    properties: {
      code: {
        type: "string",
        enum: [
          "unsupported_phrase",
          "invalid_provider_output",
          "lookup_in_progress",
          "busy",
          "provider_timeout",
          "provider_unavailable",
          "storage_failure",
        ],
      },
      message: { type: "string", minLength: 1, maxLength: 500 },
      retryable: { type: "boolean" },
    },
  },
  envelopeError: {
    type: "object",
    additionalProperties: false,
    required: ["code", "message", "retryable"],
    properties: {
      code: {
        type: "string",
        enum: [
          "invalid_request",
          "forbidden_origin",
          "not_found",
          "stale_revision",
          "payload_too_large",
          "unsupported_media_type",
          "precondition_required",
          "busy",
          "storage_failure",
        ],
      },
      message: { type: "string", minLength: 1, maxLength: 500 },
      retryable: { type: "boolean" },
    },
  },
  historyPage: {
    type: "object",
    additionalProperties: false,
    required: ["items", "nextBefore"],
    properties: {
      items: {
        type: "array",
        items: {
          type: "object",
          additionalProperties: false,
          required: ["id", "cardId", "phrase", "sourceLanguage", "lookedUpAt"],
          properties: {
            id: decimalString,
            cardId: uuidString,
            phrase: { type: "string", minLength: 1, maxLength: 160 },
            sourceLanguage: { type: "string", const: "ru" },
            lookedUpAt: { type: "string", format: "date-time" },
          },
        },
      },
      nextBefore: { type: ["string", "null"], pattern: DECIMAL_PATTERN },
    },
  },
};

const validateWire = Object.fromEntries(
  Object.entries(wireSchemas).map(([name, schema]) => [name, ajv.compile(schema)]),
);

const EVENT_SCHEMAS = {
  accepted: "accepted",
  preview: "preview",
  complete: "complete",
  lookup_error: "lookupError",
};
const TERMINAL_EVENTS = new Set(["complete", "lookup_error"]);

// ---------------------------------------------------------------------------
// SSE parsing (line-oriented per §4: an "event:" line, a "data:" line, then a
// blank line; ": " lines are comments and must be ignorable anywhere; LF and
// CRLF are both accepted line terminators).
// ---------------------------------------------------------------------------

function parseSseFrames(text) {
  const lines = text.replace(/\r\n?/g, "\n").split("\n");
  const frames = [];
  let current = null;
  for (const line of lines) {
    if (line === "") {
      if (current) {
        frames.push(current);
        current = null;
      }
      continue;
    }
    if (line.startsWith(":")) continue; // SSE comment, ignored anywhere
    const colon = line.indexOf(":");
    const field = colon === -1 ? line : line.slice(0, colon);
    let value = colon === -1 ? "" : line.slice(colon + 1);
    if (value.startsWith(" ")) value = value.slice(1);
    if (field !== "event" && field !== "data") continue; // unknown fields ignored
    current ??= { event: undefined, data: undefined };
    if (field === "event") {
      current.event = value;
    } else {
      current.data = current.data === undefined ? value : `${current.data}\n${value}`;
    }
  }
  if (current) current.unterminated = true; // EOF closed an open frame
  return frames;
}

const loadStream = (rel) => {
  const raw = readText(rel);
  const frames = parseSseFrames(raw);
  return {
    raw,
    frames: frames.map((frame) => ({
      ...frame,
      dataJson: frame.data === undefined ? undefined : JSON.parse(frame.data),
    })),
  };
};

// ---------------------------------------------------------------------------
// Invariants beyond structural validation (§3, enforced here as the reference
// implementation the backend validator must match): normalized non-empty text,
// no control characters in single-line fields, no duplicate normalized phrases
// within a target's variants, and no warning duplicating a ranked variant.
// Normalization approximates the backend rule: NFC, whitespace collapsed to
// single U+0020, trimmed, lowercased.
// ---------------------------------------------------------------------------

const normalizePhrase = (value) =>
  value.normalize("NFC").replace(/\s+/gu, " ").trim().toLowerCase();

const CONTROL_RE = /[\p{Cc}]/u;

function collectSingleLineStrings(content) {
  const out = [
    ["source.phrase", content.source.phrase],
    ["meaning", content.meaning],
    ["origin.note", content.origin.note],
  ];
  content.usageNotes.forEach((note, i) => out.push([`usageNotes[${i}]`, note]));
  content.targets.forEach((target, ti) => {
    target.variants.forEach((variant, vi) => {
      for (const key of ["phrase", "register", "closenessNote", "example"]) {
        out.push([`targets[${ti}].variants[${vi}].${key}`, variant[key]]);
      }
    });
    target.warnings.forEach((warning, wi) => {
      for (const key of ["phrase", "note"]) {
        out.push([`targets[${ti}].warnings[${wi}].${key}`, warning[key]]);
      }
    });
  });
  return out;
}

function invariantViolations(content) {
  const violations = [];
  for (const [where, value] of collectSingleLineStrings(content)) {
    if (typeof value !== "string") continue;
    if (CONTROL_RE.test(value)) violations.push(`${where}: contains control characters`);
    if (normalizePhrase(value) === "") violations.push(`${where}: empty after normalization`);
  }
  content.targets.forEach((target, ti) => {
    const seen = new Map();
    target.variants.forEach((variant, vi) => {
      const key = normalizePhrase(variant.phrase);
      if (seen.has(key)) {
        violations.push(
          `targets[${ti}]: variants[${vi}] duplicates the normalized phrase of variants[${seen.get(key)}]`,
        );
      }
      seen.set(key, vi);
    });
    target.warnings.forEach((warning, wi) => {
      const key = normalizePhrase(warning.phrase);
      if (seen.has(key)) {
        violations.push(
          `targets[${ti}]: warnings[${wi}] duplicates the normalized phrase of ranked variants[${seen.get(key)}]`,
        );
      }
    });
  });
  return violations;
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

function expectValid(validate, doc, label) {
  const ok = validate(doc);
  const errors = ok ? [] : [...validate.errors];
  assert.ok(ok, `${label}: expected valid, got ${JSON.stringify(errors, null, 2)}`);
}

function expectInvalid(validate, doc, label, { path: expectedPath, keyword, missingProperty } = {}) {
  const ok = validate(doc);
  const errors = ok ? [] : [...validate.errors];
  assert.ok(!ok, `${label}: expected validation to fail but it passed`);
  assert.ok(errors.length > 0, `${label}: expected at least one error`);
  if (expectedPath !== undefined || keyword !== undefined || missingProperty !== undefined) {
    assert.ok(
      errors.some(
        (error) =>
          (expectedPath === undefined || error.instancePath === expectedPath) &&
          (keyword === undefined || error.keyword === keyword) &&
          (missingProperty === undefined || error.params?.missingProperty === missingProperty),
      ),
      `${label}: expected an error at ${JSON.stringify({ path: expectedPath, keyword, missingProperty })}, got ${JSON.stringify(errors.map(({ instancePath, keyword: kw, params }) => ({ instancePath, keyword: kw, params })), null, 2)}`,
    );
  }
  return errors;
}

function collectRefs(node, found = []) {
  if (Array.isArray(node)) {
    for (const child of node) collectRefs(child, found);
  } else if (node && typeof node === "object") {
    for (const [key, value] of Object.entries(node)) {
      if (key === "$ref" && typeof value === "string") found.push(value);
      else collectRefs(value, found);
    }
  }
  return found;
}

const seedEnvelope = (id, content) => ({
  id,
  revision: 1,
  updatedAt: "2026-12-11T09:00:00Z",
  provenance: { origin: "seed" },
  content,
});

const streams = {
  generated: loadStream("fixtures/wire/generated.sse"),
  stored: loadStream("fixtures/wire/stored.sse"),
  error: loadStream("fixtures/wire/error.sse"),
};
const expectedEventOrder = {
  "fixtures/wire/generated.sse": ["accepted", "preview", "complete"],
  "fixtures/wire/stored.sse": ["accepted", "complete"],
  "fixtures/wire/error.sse": ["accepted", "lookup_error"],
};
const streamForFile = {
  "fixtures/wire/generated.sse": streams.generated,
  "fixtures/wire/stored.sse": streams.stored,
  "fixtures/wire/error.sse": streams.error,
};

const request = readJson("fixtures/wire/lookup-request.json");
const historyPage = readJson("fixtures/wire/history-page.json");
const envelopeError = readJson("fixtures/wire/error.json");

const fixtures = {
  tighten: readJson("fixtures/seed/tighten-screws.json"),
  dirty: readJson("fixtures/seed/dirty-laundry.json"),
  fake: readJson("fixtures/fake/make-mountain.json"),
};

const generatedComplete = streams.generated.frames.find((f) => f.event === "complete").dataJson;
const storedComplete = streams.stored.frames.find((f) => f.event === "complete").dataJson;
const generatedPreview = streams.generated.frames.find((f) => f.event === "preview").dataJson;

describe("environment", () => {
  it("runs on Node 24 or newer, offline, with no database or provider credential", () => {
    assert.ok(
      Number(process.versions.node.split(".")[0]) >= 24,
      `expected Node >= 24, got ${process.versions.node}`,
    );
  });
});

describe("schema documents", () => {
  it("both schemas declare Draft 2020-12 and register stable $ids", () => {
    for (const [name, schema] of [
      ["card-content.schema.json", contentSchema],
      ["card.schema.json", cardSchema],
    ]) {
      assert.equal(
        schema.$schema,
        "https://json-schema.org/draft/2020-12/schema",
        `${name} must declare Draft 2020-12`,
      );
      assert.ok(
        typeof schema.$id === "string" && schema.$id.startsWith("https://schema.phrasematch.local/"),
        `${name} must carry a .local $id that tests register without network resolution`,
      );
    }
    assert.notEqual(contentSchema.$id, cardSchema.$id);
  });

  it("every $ref resolves locally: an internal pointer or the sibling schema file", () => {
    for (const [name, schema] of [
      ["card-content.schema.json", contentSchema],
      ["card.schema.json", cardSchema],
    ]) {
      for (const ref of collectRefs(schema)) {
        assert.ok(
          ref.startsWith("#/") || ref === "card-content.schema.json",
          `${name} has a non-local $ref: ${ref}`,
        );
      }
    }
  });

  it("card.schema.json wraps card-content.schema.json", () => {
    assert.equal(cardSchema.properties.content.$ref, "card-content.schema.json");
    const card = seedEnvelope("5b1e8a4c-7d2f-4e96-8a3b-0c1d2a3e4f5b", fixtures.tighten);
    expectValid(validateCard, card, "seed envelope over the tighten-screws fixture");
  });
});

describe("curated fixtures", () => {
  for (const [name, content] of Object.entries(fixtures)) {
    it(`${name}: validates against card-content.schema.json`, () => {
      expectValid(validateCardContent, content, `fixtures: ${name}`);
    });

    it(`${name}: satisfies the invariants beyond structural validation`, () => {
      assert.deepEqual(invariantViolations(content), [], `fixtures: ${name}`);
    });
  }

  it("seed cards wrap in the Card envelope with seed provenance", () => {
    const envelopes = [
      seedEnvelope("5b1e8a4c-7d2f-4e96-8a3b-0c1d2a3e4f5b", fixtures.tighten),
      seedEnvelope("6c2d9b5a-8e1f-4d70-9b4c-1e2f3a4b5c6d", fixtures.dirty),
    ];
    for (const envelope of envelopes) {
      expectValid(validateCard, envelope, `seed envelope ${envelope.id}`);
    }
    expectValid(validateCardContent, fixtures.fake, "fake fixture re-checked");
  });

  it("match the §8 reference-card observations", () => {
    const [deTighten, enTighten] = fixtures.tighten.targets;
    assert.equal(fixtures.tighten.source.phrase, "Закручивание гаек");
    assert.deepEqual(
      deTighten.variants.map((v) => v.phrase),
      ["die Daumenschrauben anziehen", "die Zügel straffer ziehen", "Verschärfung"],
    );
    assert.deepEqual(
      enTighten.variants.map((v) => v.phrase),
      ["to tighten the screws", "to crack down", "to tighten the reins"],
    );
    assert.match(fixtures.tighten.usageNotes.join(" "), /opposite/i);
    assert.equal(fixtures.tighten.origin.status, "imagery");

    const [deDirty, enDirty] = fixtures.dirty.targets;
    assert.equal(fixtures.dirty.source.phrase, "копаться в грязном белье");
    assert.equal(deDirty.variants[0].phrase, "in fremder schmutziger Wäsche wühlen");
    assert.equal(enDirty.variants[0].phrase, "dig into someone's dirty laundry");
    assert.ok(
      enDirty.warnings.some(
        (w) => w.phrase.includes("air") && /own/.test(w.note) && /different situation/.test(w.note),
      ),
      "the English target must warn about airing one's own dirty laundry",
    );

    assert.ok(
      fixtures.fake.targets[0].variants.some(
        (v) => v.phrase === "aus einer Mücke einen Elefanten machen",
      ),
    );
    assert.ok(
      fixtures.fake.targets[1].variants.some(
        (v) => v.phrase === "to make a mountain out of a molehill",
      ),
    );
  });
});

describe("wire fixtures: one-shot payloads", () => {
  it("lookup-request.json is a valid POST /lookups body", () => {
    expectValid(validateWire.lookupRequest, request, "lookup-request.json");
    assert.equal(request.phrase, fixtures.fake.source.phrase);
  });

  it("history-page.json is a valid GET /history page with bigint-safe decimal ids", () => {
    expectValid(validateWire.historyPage, historyPage, "history-page.json");
    const ids = historyPage.items.map((item) => BigInt(item.id));
    for (let i = 1; i < ids.length; i += 1) {
      assert.ok(ids[i - 1] > ids[i], "items must be sorted by id descending");
    }
    for (const item of historyPage.items) {
      assert.equal(
        item.cardId,
        generatedComplete.card.id,
        "fixture history must point at the card the SSE fixtures serve",
      );
    }
    if (historyPage.nextBefore !== null) {
      assert.ok(
        BigInt(historyPage.nextBefore) < ids.at(-1) + 1n,
        "nextBefore must be an exclusive cursor at or below the last returned id",
      );
    }
    const phrases = new Set(historyPage.items.map((item) => item.phrase));
    assert.ok(
      phrases.has("делать из мухи слона") && phrases.has("Делать из мухи слона"),
      "history preserves the phrase exactly as submitted, including case",
    );
  });

  it("error.json is a valid pre-stream error envelope", () => {
    expectValid(validateWire.envelopeError, envelopeError, "error.json");
    assert.equal(typeof envelopeError.retryable, "boolean");
  });
});

describe("wire fixtures: SSE streams", () => {
  for (const [file, expected] of Object.entries(expectedEventOrder)) {
    const { raw, frames } = streamForFile[file];

    it(`${file}: documented event names, order, and frame rules are stated in comments`, () => {
      assert.match(raw, /Event order:/, "stream must document its event order in a comment");
      assert.match(raw, /Terminal event:/, "stream must document its terminal event");
      assert.match(raw, /followed by a blank line/, "stream must document blank-line framing");
    });

    it(`${file}: frames parse with blank-line boundaries and exactly one terminal event`, () => {
      assert.ok(raw.endsWith("\n\n"), "the final frame must be closed by a blank line");
      assert.ok(
        frames.every((frame) => !frame.unterminated),
        "no frame may be open at EOF",
      );
      assert.deepEqual(
        frames.map((frame) => frame.event),
        expected,
        "event names and order must match the contract",
      );
      const terminals = frames.filter((frame) => TERMINAL_EVENTS.has(frame.event));
      assert.equal(terminals.length, 1, "exactly one terminal event per completed stream");
      assert.equal(frames.at(-1).event, terminals[0].event, "the terminal event must be last");
      assert.ok(
        frames[0].event === "accepted",
        "accepted must be the first frame of a started stream",
      );
      assert.ok(
        frames.filter((frame) => frame.event === "preview").length <= 1,
        "preview may appear at most once",
      );
      if (!expected.includes("preview")) {
        assert.ok(
          frames.every((frame) => frame.event !== "preview"),
          `${file} must not carry a preview event`,
        );
      }
    });

    it(`${file}: each frame carries event plus single-line JSON data that validates`, () => {
      for (const frame of frames) {
        assert.ok(
          frame.event !== undefined && frame.data !== undefined,
          "each frame must carry both an event: line and a data: line",
        );
        assert.ok(
          frame.event in EVENT_SCHEMAS,
          `unknown event name in ${file}: ${frame.event}`,
        );
        assert.ok(
          !frame.data.includes("\n"),
          "data must be one JSON object on a single line",
        );
        const parsed = JSON.parse(frame.data);
        expectValid(
          validateWire[EVENT_SCHEMAS[frame.event]],
          parsed,
          `${file} ${frame.event} data`,
        );
      }
    });

    it(`${file}: parses identically with CRLF line endings`, () => {
      const crlf = raw.replace(/\n/g, "\r\n");
      assert.deepEqual(
        parseSseFrames(crlf),
        parseSseFrames(raw),
        "CRLF must parse to the same frames",
      );
    });

    it(`${file}: contains real UTF-8 text that survives a JSON round trip`, () => {
      assert.match(raw, /[^\x00-\x7f]/, "stream must carry non-ASCII UTF-8 text");
      for (const frame of frames) {
        assert.equal(
          JSON.stringify(JSON.parse(frame.data)),
          frame.data,
          "data must survive a JSON parse/serialize round trip unchanged",
        );
      }
    });
  }

  it("unknown event names parse without disturbing the terminal event", () => {
    const synthetic = [
      "event: heartbeat",
      "data: {\"tick\":1}",
      "",
      "event: accepted",
      "data: {\"requestId\":\"0d1e2f3a-4b5c-4d6e-8f70-1a2b3c4d5e6f\"}",
      "",
      "event: complete",
      "data: {} ",
      "",
    ].join("\n");
    const frames = parseSseFrames(synthetic);
    assert.deepEqual(frames.map((f) => f.event), ["heartbeat", "accepted", "complete"]);
    assert.equal(frames.at(-1).unterminated, undefined);
  });
});

describe("wire fixtures: cross-file consistency", () => {
  it("complete events carry a full Card envelope equal to the fake fixture", () => {
    expectValid(validateWire.complete, generatedComplete, "generated complete event data");
    expectValid(validateWire.complete, storedComplete, "stored complete event data");
    expectValid(validateCard, generatedComplete.card, "generated.sse card envelope");
    expectValid(validateCard, storedComplete.card, "stored.sse card envelope");
    assert.deepEqual(invariantViolations(generatedComplete.card.content), []);
    assert.equal(generatedComplete.servedFrom, "generated");
    assert.equal(storedComplete.servedFrom, "stored");
    assert.deepEqual(generatedComplete.card.content, fixtures.fake);
    assert.deepEqual(storedComplete.card, generatedComplete.card, "same card, both streams");
    assert.deepEqual(generatedComplete.card.provenance, {
      origin: "generated",
      provider: "fake",
      model: "fake-deterministic",
      promptVersion: "poc-1",
    });
  });

  it("the preview event is a real provisional variant from the fake fixture", () => {
    expectValid(validateWire.preview, generatedPreview, "generated preview data");
    assert.equal(generatedPreview.language, "de");
    assert.equal(generatedPreview.meaning, fixtures.fake.meaning);
    assert.deepEqual(generatedPreview.variant, fixtures.fake.targets[0].variants[0]);
  });

  it("stored.sse has no preview: stored hits go accepted -> complete", () => {
    assert.deepEqual(
      streams.stored.frames.map((frame) => frame.event),
      ["accepted", "complete"],
    );
  });

  it("error.sse ends in a non-retryable lookup_error; requestIds are unique UUIDs", () => {
    const last = streams.error.frames.at(-1);
    assert.equal(last.event, "lookup_error");
    assert.equal(last.dataJson.code, "unsupported_phrase");
    assert.equal(last.dataJson.retryable, false);
    const requestIds = Object.values(streams)
      .flatMap(({ frames }) => frames.filter((f) => f.event === "accepted"))
      .map((f) => f.dataJson.requestId);
    assert.equal(requestIds.length, 3);
    assert.equal(new Set(requestIds).size, 3, "requestIds must be unique per stream");
  });
});

describe("negative cases", () => {
  it("rejects the wrong target language order", () => {
    const swapped = structuredClone(fixtures.tighten);
    swapped.targets.reverse();
    expectInvalid(validateCardContent, swapped, "en before de", {
      path: "/targets/0/language",
      keyword: "const",
    });
  });

  it("rejects a variant without an example", () => {
    const missing = structuredClone(fixtures.fake);
    delete missing.targets[1].variants[1].example;
    expectInvalid(validateCardContent, missing, "missing example", {
      path: "/targets/1/variants/1",
      keyword: "required",
      missingProperty: "example",
    });
  });

  it("rejects a warning with a missing note", () => {
    const malformed = structuredClone(fixtures.dirty);
    delete malformed.targets[1].warnings[0].note;
    expectInvalid(validateCardContent, malformed, "warning without note", {
      path: "/targets/1/warnings/0",
      keyword: "required",
      missingProperty: "note",
    });
  });

  it("rejects a warning with an unknown property", () => {
    const malformed = structuredClone(fixtures.dirty);
    malformed.targets[0].warnings[0].hint = "extra";
    expectInvalid(validateCardContent, malformed, "warning with extra key", {
      path: "/targets/0/warnings/0",
      keyword: "additionalProperties",
    });
  });

  it("rejects a third target beyond de and en", () => {
    const extra = structuredClone(fixtures.tighten);
    extra.targets.push(structuredClone(fixtures.tighten.targets[0]));
    expectInvalid(validateCardContent, extra, "third target", {
      path: "/targets",
      keyword: "items",
    });
  });

  it("rejects usageNotes beyond four entries", () => {
    const many = structuredClone(fixtures.tighten);
    many.usageNotes.push("Another note.", "Yet another note.");
    expectInvalid(validateCardContent, many, "five usage notes", {
      path: "/usageNotes",
      keyword: "maxItems",
    });
  });

  it("rejects invalid provenance alternatives", () => {
    const base = seedEnvelope("7d3a9c2e-5b18-4f60-a9c7-2e3f4a5b6c7d", fixtures.tighten);

    const seedWithProvider = structuredClone(base);
    seedWithProvider.provenance.provider = "fake";
    expectInvalid(validateCard, seedWithProvider, "seed origin with provider fields", {
      path: "/provenance",
      keyword: "oneOf",
    });

    const generatedMissingModel = structuredClone(base);
    generatedMissingModel.provenance = {
      origin: "generated",
      provider: "fake",
      promptVersion: "poc-1",
    };
    expectInvalid(validateCard, generatedMissingModel, "generated without model", {
      path: "/provenance",
      keyword: "oneOf",
    });

    const unknownOrigin = structuredClone(base);
    unknownOrigin.provenance = { origin: "human" };
    expectInvalid(validateCard, unknownOrigin, "unknown origin", {
      path: "/provenance",
      keyword: "oneOf",
    });
  });

  it("rejects unknown properties, wrong order, and bad ids on one-shot payloads", () => {
    const requestExtra = structuredClone(request);
    requestExtra.sense = "literal";
    expectInvalid(validateWire.lookupRequest, requestExtra, "unknown request property", {
      path: "",
      keyword: "additionalProperties",
    });

    const requestOrder = structuredClone(request);
    requestOrder.targetLanguages = ["en", "de"];
    expectInvalid(validateWire.lookupRequest, requestOrder, "request target order", {
      path: "/targetLanguages/0",
      keyword: "const",
    });

    const historyNumberIds = structuredClone(historyPage);
    historyNumberIds.items[0].id = 197;
    expectInvalid(validateWire.historyPage, historyNumberIds, "numeric history id", {
      path: "/items/0/id",
    });

    const errorUnknownCode = structuredClone(envelopeError);
    errorUnknownCode.code = "internal_error";
    expectInvalid(validateWire.envelopeError, errorUnknownCode, "unknown envelope code", {
      path: "/code",
      keyword: "enum",
    });

    const generatedWrongServedFrom = structuredClone(generatedComplete);
    generatedWrongServedFrom.servedFrom = "cache";
    expectInvalid(validateWire.complete, generatedWrongServedFrom, "unknown servedFrom", {
      path: "/servedFrom",
      keyword: "enum",
    });
  });

  it("flags invariants beyond structural validation that the schema alone misses", () => {
    const blank = structuredClone(fixtures.fake);
    blank.meaning = "   ";
    expectValid(validateCardContent, blank, "schema alone accepts a whitespace-only meaning");
    assert.ok(
      invariantViolations(blank).some((v) => v.startsWith("meaning:")),
      "normalized-empty invariant must reject a whitespace-only meaning",
    );

    const control = structuredClone(fixtures.fake);
    control.targets[0].variants[0].example = "Zeile eins\u0001Zeile zwei";
    expectValid(validateCardContent, control, "schema alone accepts a control character");
    assert.ok(
      invariantViolations(control).some((v) => v.includes("control characters")),
      "control-character invariant must reject a C0 control character inside a single-line field",
    );

    const warningDup = structuredClone(fixtures.dirty);
    warningDup.targets[0].warnings[0].phrase = warningDup.targets[0].variants[0].phrase;
    assert.ok(
      invariantViolations(warningDup).some((v) => /warnings\[0\] duplicates/.test(v)),
      "a warning may not duplicate a ranked variant phrase",
    );

    const variantDup = structuredClone(fixtures.fake);
    variantDup.targets[1].variants[1].phrase = variantDup.targets[1].variants[0].phrase;
    assert.ok(
      invariantViolations(variantDup).some((v) => /variants\[1\] duplicates/.test(v)),
      "variant phrases must be unique per target after normalization",
    );
  });
});
