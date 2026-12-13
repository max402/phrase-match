// PhraseMatch browser card renderer (T-020).
//
// Renders provisional (preview) and complete cards into a DOM container using
// native elements, text nodes, semantic headings and ordered lists. Source and
// target text is marked with its language via the `lang` attribute.
//
// Independent of networking and any application framework: T-015 and T-022
// reuse renderPreview/renderCard as-is. Contract: docs/plan/poc-plan.md
// §3 (card data model) and §4 (SSE events).
//
// The only DOM APIs used are createElement, createTextNode, appendChild,
// removeChild, firstChild, the textContent setter, the lang property and —
// for the optional T-022 Copy controls only — a button's type property and
// a click listener, so a minimal test double can stand in for a real document.

const LANGUAGE_NAMES = Object.freeze({ de: "German", en: "English" });

function languageName(code) {
  return LANGUAGE_NAMES[code] ?? code;
}

function documentOf(container) {
  const doc = container?.ownerDocument;
  if (doc == null || typeof doc.createElement !== "function") {
    throw new TypeError("container must belong to a document");
  }
  return doc;
}

// Replace the container contents on every call so a complete card always
// repaints over any earlier provisional display.
function clear(container) {
  while (container.firstChild) container.removeChild(container.firstChild);
}

function element(doc, tagName, text, lang) {
  const node = doc.createElement(tagName);
  if (text !== undefined) node.appendChild(doc.createTextNode(text));
  if (lang) node.lang = lang;
  return node;
}

// "Example: " is an English label; only the example text itself is marked
// with the target language, so assistive technology does not read the label
// as German (poc-plan review round 1).
function exampleParagraph(doc, lang, example) {
  const paragraph = doc.createElement("p");
  paragraph.appendChild(doc.createTextNode("Example: "));
  paragraph.appendChild(element(doc, "span", example, lang));
  return paragraph;
}

function list(doc, tagName, items) {
  const ul = doc.createElement(tagName);
  for (const item of items) ul.appendChild(doc.createElement("li")).appendChild(item);
  return ul;
}

/**
 * Render a provisional `preview` event payload ({meaning, language, variant},
 * poc-plan §4) into container: the provisional label, the interpreted meaning
 * and one ranked target variant with its example.
 */
export function renderPreview(container, preview) {
  const doc = documentOf(container);
  clear(container);

  const section = doc.createElement("section");
  section.appendChild(element(doc, "h2", "Provisional"));
  section.appendChild(element(doc, "p", preview.meaning));

  const variant = preview.variant;
  if (variant) {
    const lang = preview.language;
    section.appendChild(element(doc, "h3", languageName(lang)));
    section.appendChild(element(doc, "p", variant.phrase, lang));
    section.appendChild(exampleParagraph(doc, lang, variant.example));
  }

  container.appendChild(section);
}

/**
 * Render a complete `card` ({id, revision, updatedAt, provenance, content},
 * poc-plan §3–§4) into container. Content order: source, meaning, then each
 * target in contract order (de, en) with ranked variants — register, closeness
 * note and example per variant — followed by that target's warnings, then
 * usage notes and origin. Empty usageNotes and warnings sections are omitted.
 *
 * @param {object} [options]
 * @param {(phrase: string) => void} [options.onCopy] When supplied, every
 *   completed variant carries one native `type="button"` Copy control whose
 *   accessible name identifies its language and one-based rank; activating
 *   it invokes the callback with exactly `variant.phrase`. Callers that
 *   omit it (the T-020 contract) render without Copy controls.
 */
export function renderCard(container, card, { onCopy } = {}) {
  const doc = documentOf(container);
  clear(container);

  const content = card?.content ?? {};
  const source = content.source ?? {};

  const section = doc.createElement("section");
  section.appendChild(element(doc, "h2", source.phrase ?? "", source.language));

  section.appendChild(element(doc, "h3", "Meaning"));
  section.appendChild(element(doc, "p", content.meaning ?? ""));

  for (const target of content.targets ?? []) {
    const lang = target.language;
    section.appendChild(element(doc, "h3", languageName(lang)));

    // Variant list position is the rank (poc-plan §3).
    const variants = doc.createElement("ol");
    const variantList = target.variants ?? [];
    for (const [rank, variant] of variantList.entries()) {
      const item = doc.createElement("li");
      item.appendChild(element(doc, "strong", variant.phrase, lang));
      item.appendChild(element(doc, "p", `Register: ${variant.register}`));
      item.appendChild(element(doc, "p", variant.closenessNote));
      item.appendChild(exampleParagraph(doc, lang, variant.example));
      if (typeof onCopy === "function") {
        // One Copy control per completed variant (T-022). Its visible text
        // is its accessible name and identifies the language and the
        // one-based rank; a native <button type="button"> is keyboard
        // operable without leaving the list.
        const copy = doc.createElement("button");
        copy.type = "button";
        copy.appendChild(doc.createTextNode(`Copy ${languageName(lang)} variant ${rank + 1}`));
        copy.addEventListener("click", () => onCopy(variant.phrase));
        item.appendChild(copy);
      }
      variants.appendChild(item);
    }
    section.appendChild(variants);

    const warnings = target.warnings ?? [];
    if (warnings.length > 0) {
      section.appendChild(element(doc, "h4", "Warnings"));
      // Each warning is one <li> directly under the <ul> (the generic list()
      // helper would wrap these pre-built items in a second, invalid <li>).
      const ul = doc.createElement("ul");
      for (const warning of warnings) {
        const item = doc.createElement("li");
        item.appendChild(element(doc, "strong", warning.phrase, lang));
        item.appendChild(doc.createTextNode(` ${warning.note}`));
        ul.appendChild(item);
      }
      section.appendChild(ul);
    }
  }

  const usageNotes = content.usageNotes ?? [];
  if (usageNotes.length > 0) {
    section.appendChild(element(doc, "h3", "Usage notes"));
    section.appendChild(list(doc, "ul", usageNotes.map((note) => element(doc, "span", note))));
  }

  const origin = content.origin;
  if (origin) {
    section.appendChild(element(doc, "h3", `Origin: ${origin.status}`));
    section.appendChild(element(doc, "p", origin.note));
  }

  container.appendChild(section);
}