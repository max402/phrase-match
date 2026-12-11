// Tests for web/card.mjs (T-020). Runs offline on Node 24:
//   node --test web/card.test.mjs
//
// A minimal DOM test double stands in for the browser: it implements only the
// APIs the renderer uses (createElement, createTextNode, appendChild,
// removeChild, firstChild, textContent, lang). Fixture-driven cases read the
// checked-in wire and seed fixtures from contract/fixtures.

import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import { renderPreview, renderCard } from "./card.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const fixturesDir = path.resolve(here, "..", "contract", "fixtures");

const readText = (rel) => readFileSync(path.join(fixturesDir, rel), "utf8");
const readJson = (rel) => JSON.parse(readText(rel));

// --- Minimal DOM test double -------------------------------------------------

class TextNode {
  constructor(data) {
    this.nodeType = 3;
    this._data = String(data);
    this.parentNode = null;
  }
  get data() {
    return this._data;
  }
  get textContent() {
    return this._data;
  }
}

class Element {
  constructor(tagName, doc) {
    this.nodeType = 1;
    this.tagName = tagName.toUpperCase();
    this.ownerDocument = doc;
    this.childNodes = [];
    this.parentNode = null;
    this.lang = "";
  }
  get firstChild() {
    return this.childNodes[0] ?? null;
  }
  appendChild(node) {
    node.parentNode = this;
    this.childNodes.push(node);
    return node;
  }
  removeChild(node) {
    const index = this.childNodes.indexOf(node);
    if (index === -1) throw new Error("removeChild: node is not a child");
    this.childNodes.splice(index, 1);
    node.parentNode = null;
    return node;
  }
  get textContent() {
    return this.childNodes.map((child) => child.textContent).join("");
  }
  set textContent(value) {
    this.childNodes = [];
    this.appendChild(new TextNode(value));
  }
}

function makeDocument() {
  const doc = {
    createElement(tagName) {
      return new Element(tagName, doc);
    },
    createTextNode(data) {
      return new TextNode(data);
    },
  };
  return doc;
}

// The container sits inside an English-language ancestor (the page's own
// language) so that untranslated UI labels resolve to "en" through
// effectiveLang, matching how the renderer is used on a real page.
function makeContainer() {
  const doc = makeDocument();
  const page = doc.createElement("html");
  page.lang = "en";
  const container = doc.createElement("div");
  page.appendChild(container);
  return container;
}

// --- Tree helpers -------------------------------------------------------------

function* walk(node) {
  yield node;
  for (const child of node.childNodes ?? []) yield* walk(child);
}

function findAll(root, predicate) {
  const out = [];
  for (const node of walk(root)) if (predicate(node)) out.push(node);
  return out;
}

const elementsWithTag = (root, tagName) =>
  findAll(root, (node) => node.nodeType === 1 && node.tagName === tagName);

const headingsWithText = (root, tagName, text) =>
  elementsWithTag(root, tagName).filter((node) => node.textContent === text);

// Effective language: the `lang` of the nearest ancestor carrying one, or ""
// for the page's own language (English). Text nodes inherit from their parent.
function effectiveLang(node) {
  let current = node;
  while (current != null) {
    if (current.lang) return current.lang;
    current = current.parentNode;
  }
  return "";
}

const textNodes = (root, predicate) =>
  findAll(root, (node) => node.nodeType === 3 && predicate(node));

// Asserts a fixture string is rendered literally: exactly one element shows it
// and that element holds it in a single text node. A SPAN wrapper is allowed
// (it carries the target-language mark); parsed markup elements are not.
function assertRenderedAsText(container, text, label) {
  const hosts = findAll(container, (node) => node.nodeType === 1 && node.textContent === text);
  assert.equal(hosts.length, 1, `${label} is rendered exactly once`);
  assert.deepEqual(
    hosts[0].childNodes.map((child) => child.nodeType),
    [3],
    `${label} lives in a single text node`
  );
}

// Language-name headings are English UI labels even though they introduce
// foreign-language sections (poc-plan review round 1).
const LANGUAGE_HEADINGS = { de: "German", en: "English" };

// --- SSE fixture decoding ------------------------------------------------------

// poc-plan §4 frame rule: each frame is one "event:" line plus one "data:"
// line, then a blank line; ": " lines are comments and are ignored.
function parseSse(text) {
  const events = [];
  let frame = {};
  const flush = () => {
    if (frame.event) events.push(frame);
    frame = {};
  };
  for (const line of text.split(/\r?\n/)) {
    if (line === "") {
      flush();
    } else if (line.startsWith(":")) {
      continue;
    } else if (line.startsWith("event:")) {
      frame.event = line.slice("event:".length).trim();
    } else if (line.startsWith("data:")) {
      frame.data = JSON.parse(line.slice("data:".length).trim());
    }
  }
  flush();
  return events;
}

const sseEvents = (rel) => parseSse(readText(rel));

function wrapSeedContent(content) {
  return {
    id: "00000000-0000-4000-8000-000000000001",
    revision: 1,
    updatedAt: "2026-12-11T10:00:00Z",
    provenance: { origin: "seed" },
    content,
  };
}

// --- generated.sse: preview then complete replaces it --------------------------

describe("renderPreview on the generated.sse preview event", () => {
  it("displays the provisional label, meaning and the variant example", () => {
    const preview = sseEvents("wire/generated.sse").find((e) => e.event === "preview").data;
    const container = makeContainer();
    renderPreview(container, preview);

    const text = container.textContent;
    assert.match(text, /Provisional/, "provisional label is shown");
    assert.ok(text.includes(preview.meaning), "interpreted meaning is shown");
    assert.ok(text.includes(preview.variant.example), "variant example is shown");
    assert.equal(headingsWithText(container, "H2", "Provisional").length, 1);
  });

  it("marks the provisional variant with its language", () => {
    const preview = sseEvents("wire/generated.sse").find((e) => e.event === "preview").data;
    const container = makeContainer();
    renderPreview(container, preview);

    const phrases = findAll(container, (n) => n.textContent === preview.variant.phrase);
    assert.ok(phrases.length > 0, "variant phrase is displayed");
    assert.ok(
      phrases.some((n) => n.lang === preview.language),
      "variant phrase is marked with its language"
    );
  });

  it("keeps the language heading and Example label in English, marking only the example text", () => {
    const preview = sseEvents("wire/generated.sse").find((e) => e.event === "preview").data;
    const container = makeContainer();
    renderPreview(container, preview);

    const headings = headingsWithText(container, "H3", LANGUAGE_HEADINGS[preview.language]);
    assert.equal(headings.length, 1, "the language heading is shown");
    assert.equal(
      effectiveLang(headings[0]),
      "en",
      "the heading label resolves to English"
    );

    const labels = textNodes(container, (node) => node.textContent.startsWith("Example:"));
    assert.equal(labels.length, 1, "the Example label is shown once");
    assert.equal(
      effectiveLang(labels[0]),
      "en",
      "the Example label resolves to English"
    );

    const examples = textNodes(container, (node) => node.textContent === preview.variant.example);
    assert.equal(examples.length, 1, "the example text is shown once");
    assert.equal(effectiveLang(examples[0]), preview.language, "the example text is marked de");
  });

  it("renders the complete card from generated.sse, replacing all provisional content", () => {
    const events = sseEvents("wire/generated.sse");
    const preview = events.find((e) => e.event === "preview").data;
    const card = events.find((e) => e.event === "complete").data.card;
    const container = makeContainer();

    renderPreview(container, preview);
    assert.match(container.textContent, /Provisional/);

    renderCard(container, card);
    const text = container.textContent;
    assert.ok(!text.includes("Provisional"), "provisional content is fully replaced");

    // Contract order: source, meaning, German, English.
    const content = card.content;
    assert.ok(text.includes(content.source.phrase), "source phrase is shown");
    assert.ok(text.includes(content.meaning), "meaning is shown");
    const deHeading = headingsWithText(container, "H3", "German");
    const enHeading = headingsWithText(container, "H3", "English");
    assert.equal(deHeading.length, 1);
    assert.equal(enHeading.length, 1);
    assert.ok(
      text.indexOf(deHeading[0].textContent) < text.indexOf(enHeading[0].textContent),
      "German section precedes English section"
    );

    // Ranked variants per target, in list order.
    for (const target of content.targets) {
      for (const variant of target.variants) {
        assert.ok(text.includes(variant.phrase), `variant ${variant.phrase} is shown`);
        assert.ok(text.includes(variant.register), `register ${variant.register} is shown`);
        assert.ok(text.includes(variant.closenessNote), "closeness note is shown");
        assert.ok(text.includes(variant.example), "example is shown");
      }
    }

    assert.ok(text.includes(content.usageNotes[0]), "usage notes are shown");
    assert.ok(text.includes(content.origin.note), "origin note is shown");
    assert.equal(headingsWithText(container, "H3", "Origin: imagery").length, 1);

    // The English target has no warnings; the German one has exactly one.
    assert.equal(headingsWithText(container, "H4", "Warnings").length, 1);
    assert.ok(text.includes(content.targets[0].warnings[0].note));
  });
});

// --- Seed fixtures: ranked alternatives and language-specific details ----------

for (const rel of ["seed/dirty-laundry.json", "seed/tighten-screws.json"]) {
  describe(`renderCard on ${rel}`, () => {
    it("displays ranked alternatives with rank order, registers and language marks", () => {
      const card = wrapSeedContent(readJson(rel));
      const container = makeContainer();
      renderCard(container, card);

      const content = card.content;
      const lists = elementsWithTag(container, "OL");
      assert.equal(lists.length, content.targets.length, "one ordered list per target");
      content.targets.forEach((target, i) => {
        const items = elementsWithTag(lists[i], "LI");
        assert.equal(items.length, target.variants.length, "one list item per variant");
        target.variants.forEach((variant, rank) => {
          const itemText = items[rank].textContent;
          assert.ok(itemText.startsWith(variant.phrase), `rank ${rank + 1} is ${variant.phrase}`);
          assert.ok(itemText.includes(variant.register), "register is shown");
          assert.ok(itemText.includes(variant.closenessNote), "closeness note is shown");
          assert.ok(itemText.includes(variant.example), "example is shown");
        });
      });

      // Source and target text carry their language.
      const sourceMarks = findAll(container, (n) => n.textContent === content.source.phrase);
      assert.ok(sourceMarks.some((n) => n.lang === content.source.language), "source is marked ru");
      for (const target of content.targets) {
        const marks = findAll(container, (n) =>
          n.lang === target.language &&
          target.variants.some((v) => n.textContent.includes(v.phrase))
        );
        assert.ok(marks.length > 0, `${target.language} variant text is marked ${target.language}`);
      }
    });

    it("marks example text with the target language, not the heading or Example label", () => {
      const content = readJson(rel);
      const container = makeContainer();
      renderCard(container, wrapSeedContent(content));

      for (const target of content.targets) {
        const headings = headingsWithText(container, "H3", LANGUAGE_HEADINGS[target.language]);
        assert.equal(headings.length, 1, "the language heading is shown");
        assert.equal(
          effectiveLang(headings[0]),
          "en",
          "the heading label resolves to English"
        );

        for (const variant of target.variants) {
          const exampleHosts = findAll(
            container,
            (node) => node.nodeType === 1 && node.textContent === variant.example
          );
          assert.equal(exampleHosts.length, 1, "the example text is shown once");
          assert.equal(
            effectiveLang(exampleHosts[0]),
            target.language,
            "example text carries the target language"
          );

          const labels = textNodes(exampleHosts[0].parentNode, (node) =>
            node.textContent.startsWith("Example:")
          );
          assert.equal(labels.length, 1, "the Example label precedes the example");
          assert.equal(
            effectiveLang(labels[0]),
            "en",
            "the Example label resolves to English"
          );
        }
      }
    });
  });
}

describe("renderCard on seed/dirty-laundry.json warnings", () => {
  it("displays the dirty-laundry warning for both targets", () => {
    const content = readJson("seed/dirty-laundry.json");
    const container = makeContainer();
    renderCard(container, wrapSeedContent(content));

    const text = container.textContent;
    assert.equal(headingsWithText(container, "H4", "Warnings").length, 2);
    for (const target of content.targets) {
      for (const warning of target.warnings) {
        assert.ok(text.includes(warning.phrase), `warning phrase ${warning.phrase} is shown`);
        assert.ok(text.includes(warning.note), `warning note is shown`);
      }
    }
  });

  it("renders each warning as one direct list item, not a nested list", () => {
    const content = readJson("seed/dirty-laundry.json");
    const container = makeContainer();
    renderCard(container, wrapSeedContent(content));

    for (const target of content.targets) {
      for (const warning of target.warnings) {
        // Exactly one <li> carries this warning.
        const items = elementsWithTag(container, "LI").filter((node) =>
          node.textContent.startsWith(warning.phrase)
        );
        assert.equal(items.length, 1, `warning ${warning.phrase} is a single list item`);

        // It sits directly under a <ul> and is not wrapped in another <li>.
        const ul = items[0].parentNode;
        assert.equal(ul.tagName, "UL", "the warning list item's parent is a <ul>");
        assert.equal(
          findAll(items[0], (n) => n.nodeType === 1 && n.tagName === "LI").length,
          1,
          "the warning list item is not nested inside another list item"
        );

        // That <ul> holds exactly one direct <li> per warning for this target.
        const directItems = ul.childNodes.filter(
          (n) => n.nodeType === 1 && n.tagName === "LI"
        );
        assert.equal(
          directItems.length,
          target.warnings.length,
          "one direct list item per warning"
        );
      }
    }
  });
});

// --- Markup is displayed literally; empty sections are omitted ------------------

describe("renderCard literal text and omitted sections", () => {
  it("displays fixture-style text containing markup literally", () => {
    const content = {
      source: { phrase: "тест <b>bold</b> & «кавычки»", language: "ru" },
      meaning: "meaning <script>alert(1)</script>",
      targets: [
        {
          language: "de",
          variants: [
            {
              phrase: "eine <em>Schleife</em>",
              register: "formal <b>",
              closenessNote: "note & note",
              example: "ein <i>Beispiel</i>",
            },
          ],
          warnings: [{ phrase: "<br/>", note: "warn <u>up</u>" }],
        },
        {
          language: "en",
          variants: [
            { phrase: "a <span>tag</span>", register: "neutral", closenessNote: "n", example: "e" },
          ],
          warnings: [],
        },
      ],
      usageNotes: [],
      origin: { status: "unknown", note: "origin <hr>" },
    };
    const container = makeContainer();
    renderCard(container, wrapSeedContent(content));

    const text = container.textContent;
    assert.ok(text.includes(content.source.phrase), "source markup is literal text");
    assert.ok(text.includes(content.meaning), "meaning markup is literal text");
    assert.ok(text.includes(content.targets[0].variants[0].phrase), "variant markup is literal");
    assert.ok(text.includes("warn <u>up</u>"), "warning markup is literal");
    assert.ok(text.includes("origin <hr>"), "origin note markup is literal");

    // Nothing was parsed into elements: no B/SCRIPT/EM/BR/HR/U nodes exist.
    // SPAN is allowed — it wraps the example text as the language mark — so
    // each fixture string is instead asserted to live in exactly one element
    // holding a single text node.
    for (const tag of ["B", "SCRIPT", "EM", "BR", "HR", "U"]) {
      assert.deepEqual(elementsWithTag(container, tag), [], `<${tag.toLowerCase()}> is not an element`);
    }
    assertRenderedAsText(container, content.source.phrase, "source phrase");
    assertRenderedAsText(container, content.meaning, "meaning");
    for (const target of content.targets) {
      for (const variant of target.variants) {
        assertRenderedAsText(container, variant.phrase, `variant phrase ${variant.phrase}`);
        assertRenderedAsText(container, variant.closenessNote, "closeness note");
        assertRenderedAsText(container, variant.example, "example");

        const registers = textNodes(
          container,
          (node) => node.textContent === `Register: ${variant.register}`
        );
        assert.equal(registers.length, 1, "register is literal text");
      }
      for (const warning of target.warnings) {
        assertRenderedAsText(container, warning.phrase, "warning phrase");
        const notes = textNodes(
          container,
          (node) => node.textContent === ` ${warning.note}`
        );
        assert.equal(notes.length, 1, "warning note is literal text");
      }
    }
    assertRenderedAsText(container, content.origin.note, "origin note");
  });

  it("omits empty usage-notes and warnings sections", () => {
    const content = {
      source: { phrase: "проверка", language: "ru" },
      meaning: "a check",
      targets: [
        {
          language: "de",
          variants: [
            { phrase: "eine Prüfung", register: "neutral", closenessNote: "n", example: "e" },
          ],
          warnings: [],
        },
        {
          language: "en",
          variants: [
            { phrase: "a check", register: "neutral", closenessNote: "n", example: "e" },
          ],
          warnings: [],
        },
      ],
      usageNotes: [],
      origin: { status: "unknown", note: "note" },
    };
    const container = makeContainer();
    renderCard(container, wrapSeedContent(content));

    assert.equal(headingsWithText(container, "H3", "Usage notes").length, 0);
    assert.equal(headingsWithText(container, "H4", "Warnings").length, 0);
    assert.ok(!container.textContent.includes("Usage notes"));
    assert.ok(!container.textContent.includes("Warnings"));
  });
});

// --- Container replacement ------------------------------------------------------

describe("renderCard replaces container contents on each call", () => {
  it("clears a previously rendered card", () => {
    const container = makeContainer();
    const first = wrapSeedContent(readJson("seed/dirty-laundry.json"));
    const second = wrapSeedContent(readJson("seed/tighten-screws.json"));

    renderCard(container, first);
    assert.match(container.textContent, /копаться в грязном белье/);

    renderCard(container, second);
    assert.ok(!container.textContent.includes("копаться"), "first card is gone");
    assert.ok(container.textContent.includes("Закручивание гаек"), "second card is shown");
    assert.equal(elementsWithTag(container, "SECTION").length, 1, "exactly one section remains");
  });
});