// Regenerates web/schemas.gen.mjs from the checked-in contract.
//
// The browser lookup client cannot read contract/* off disk, so:
// - the two shared schema documents (contract/card.schema.json and
//   contract/card-content.schema.json) are embedded as plain JS objects, and
// - the inline wire schemas of contract/tests/contract.test.mjs (the
//   `wireSchemas` object and the `EVENT_SCHEMAS` name map — the event
//   envelopes poc-plan §4 defines in prose, which the contract tests compile
//   with Ajv) are extracted from that test file and embedded too, so the
//   client validates the same event shapes the contract tests enforce
//   (review round 5). No runtime dependency and no fetch: everything lands
//   in web/schemas.gen.mjs as plain JS objects.
//
// Run this script whenever a schema file or the contract test's wire schemas
// change:
//
//   node web/generate-schemas.mjs
//
// web/contract-validate.test.mjs fails if the embedded copies and the
// sources drift apart.

import { readFileSync, writeFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const contractDir = path.resolve(here, "..", "contract");

const readSchema = (file) => JSON.parse(readFileSync(path.join(contractDir, file), "utf8"));

/**
 * Extracts the inline `wireSchemas` and `EVENT_SCHEMAS` definitions from the
 * source of contract/tests/contract.test.mjs.
 *
 * The definitions are self-contained JavaScript: a few const declarations
 * (UUID_PATTERN, utcDateTime, noteRef, ...), the `wireSchemas` object
 * literal and the `EVENT_SCHEMAS` map, referencing only CONTENT_ID and
 * CARD_ID from outside. Both $ids are re-declared from the source file and
 * the slice is evaluated in a function scope, so what comes out is exactly
 * what the contract tests compile with Ajv — no hand-copied duplicate that
 * could drift.
 *
 * @param {string} testSource the full text of contract/tests/contract.test.mjs
 * @returns {{wireSchemas: object, EVENT_SCHEMAS: object}}
 */
export function extractWireSchemas(testSource) {
  const contentId = /^const CONTENT_ID = "([^"]+)";$/m.exec(testSource);
  const cardId = /^const CARD_ID = "([^"]+)";$/m.exec(testSource);
  if (contentId === null || cardId === null) {
    throw new Error(
      "contract test: could not locate the CONTENT_ID/CARD_ID definitions to extract the wire schemas"
    );
  }

  const sliceStart = testSource.indexOf("const UUID_PATTERN");
  const wsStart = testSource.indexOf("const wireSchemas = ");
  const wsOpen = wsStart === -1 ? -1 : testSource.indexOf("{", wsStart);
  const wsEnd = wsOpen === -1 ? -1 : matchObjectEnd(testSource, wsOpen);
  const evStart = testSource.indexOf("const EVENT_SCHEMAS = ");
  const evOpen = evStart === -1 ? -1 : testSource.indexOf("{", evStart);
  const evEnd = evOpen === -1 ? -1 : matchObjectEnd(testSource, evOpen);
  if (
    sliceStart === -1 ||
    wsOpen === -1 ||
    wsEnd === -1 ||
    evOpen === -1 ||
    evEnd === -1 ||
    sliceStart > wsStart
  ) {
    throw new Error(
      "contract test: could not locate the wireSchemas/EVENT_SCHEMAS definitions to extract"
    );
  }

  const preamble =
    `const CONTENT_ID = ${JSON.stringify(contentId[1])};\n` +
    `const CARD_ID = ${JSON.stringify(cardId[1])};\n`;
  const body =
    testSource.slice(sliceStart, wsEnd) + "\n" + testSource.slice(evStart, evEnd);
  const factory = new Function(`${preamble}\n${body}\nreturn { wireSchemas, EVENT_SCHEMAS };`);
  return factory();
}

/** Returns the index just past the "}" closing the "{" found at `open`. */
function matchObjectEnd(text, open) {
  let depth = 0;
  let quote = null;
  for (let i = open; i < text.length; i += 1) {
    const ch = text[i];
    if (quote !== null) {
      if (ch === "\\") i += 1; // a skip inside a string literal
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === '"' || ch === "'" || ch === "`") quote = ch;
    else if (ch === "{") depth += 1;
    else if (ch === "}") {
      depth -= 1;
      if (depth === 0) return i + 1;
    }
  }
  return -1;
}

const isMain =
  process.argv[1] !== undefined &&
  import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;

if (isMain) {
  const sources = [
    ["CARD_SCHEMA", "card.schema.json"],
    ["CARD_CONTENT_SCHEMA", "card-content.schema.json"],
  ];

  const parts = sources.map(
    ([name, file]) =>
      `// Source: contract/${file}\nexport const ${name} = ${JSON.stringify(
        readSchema(file),
        null,
        2
      )};`
  );

  const testSource = readFileSync(path.join(contractDir, "tests", "contract.test.mjs"), "utf8");
  const { wireSchemas, EVENT_SCHEMAS } = extractWireSchemas(testSource);
  parts.push(
    `// Source: contract/tests/contract.test.mjs — the inline wireSchemas and\n` +
      `// EVENT_SCHEMAS definitions the contract tests compile with Ajv (poc-plan\n` +
      `// §4 event envelopes). Extracted by web/generate-schemas.mjs.\n` +
      `export const WIRE_SCHEMAS = ${JSON.stringify(wireSchemas, null, 2)};\n\n` +
      `export const EVENT_SCHEMAS = ${JSON.stringify(EVENT_SCHEMAS, null, 2)};`
  );

  const out = `// Generated by web/generate-schemas.mjs — do not edit by hand.
// Embedded copies of the shared contract schemas and of the contract
// tests' inline wire event schemas for the browser client; regenerate with
// "node web/generate-schemas.mjs" after editing either source.

${parts.join("\n\n")}
`;

  writeFileSync(path.join(here, "schemas.gen.mjs"), out, "utf8");
  console.log("wrote web/schemas.gen.mjs");
}