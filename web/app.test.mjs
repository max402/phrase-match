// Tests for the practical writer lookup page (T-022): the page wiring in
// web/app.mjs (bindLookupPage) and the Copy controls of web/card.mjs. Runs
// offline on Node 24:
//
//   node --test web/app.test.mjs        (or web/*.test.mjs)
//
// The real T-021 transport runs throughout: a minimal DOM double stands in
// for the page, and an injected fetchImpl answers with real Response bodies
// whose `Content-Type: text/event-stream` streams are assembled frame by
// frame. The shared wire fixture contract/fixtures/wire/generated.sse is
// read from disk and its terminal `complete` frame is held back until the
// test has asserted the visible preview (AC7), so the preview-to-completion
// replacement is proven, not hoped for. A stored completion is built from
// contract/fixtures/seed/tighten-screws.json wrapped in its seed envelope;
// the reviewed-only miss is defined inline with an accepted frame and the
// exact coverage error. Supersession (AC10) uses a controlled lookupImpl
// that delivers late events or settles after its abort, so the UI identity
// guard is tested directly instead of through a race.

import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import { InterruptedLookupError } from "./lookup-client.mjs";
import { bindLookupPage } from "./app.mjs";
import { renderCard } from "./card.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const fixturesDir = path.resolve(here, "..", "contract", "fixtures");

const readText = (rel) => readFileSync(path.join(fixturesDir, rel), "utf8");
const readJson = (rel) => JSON.parse(readText(rel));

/** The shared cold-miss fixture, exercised through the real transport. */
const GENERATED_SSE = readText("wire/generated.sse");

/** The two seed phrases the example buttons carry (AC1). */
const TIGHTEN_SCREWS = "Закручивание гаек";
const DIRTY_LAUNDRY = "копаться в грязном белье";

/** The reviewed-only miss, defined inline (the Interface fixture). */
const REVIEWED_ONLY_ERROR = {
  code: "unsupported_phrase",
  message: "No reviewed card is available for this phrase.",
  retryable: false,
};

const ACCEPTED = { requestId: "00000000-0000-4000-8000-00000000000a" };

// --- fixtures ------------------------------------------------------------------

/** Decode the poc-plan §4 frames of an SSE document ({event, data} pairs). */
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

const generatedEvents = parseSse(GENERATED_SSE);
const GENERATED_PREVIEW = generatedEvents.find((e) => e.event === "preview").data;
const GENERATED_COMPLETE = generatedEvents.find((e) => e.event === "complete").data;

/**
 * A stored completion built from the tighten-screws seed fixture and its
 * seed envelope: the card schema's seed provenance ({origin: "seed"}), as
 * stored.sse wraps a card.
 */
const SEED_CARD = {
  id: "00000000-0000-4000-8000-000000000001",
  revision: 1,
  updatedAt: "2026-12-11T10:00:00Z",
  provenance: { origin: "seed" },
  content: readJson("seed/tighten-screws.json"),
};
const STORED_COMPLETE = { card: SEED_CARD, servedFrom: "stored" };

/**
 * Split the fixture so its terminal frame can be held back (AC7). The match
 * is the `event: complete` line of the terminal frame itself — the fixture's
 * introductory comments also say "Terminal event: complete", and matching
 * that prose would hold back the accepted and preview frames too. The slices
 * are the original bytes, so the transport parses them unchanged.
 */
function gateAtComplete(text) {
  const at = text.search(/^event: complete\r?$/m);
  assert.ok(at > 0, "the fixture carries a complete frame");
  return [text.slice(0, at), text.slice(at)];
}

// --- async helpers ---------------------------------------------------------------

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function waitFor(predicate, { timeoutMs = 3000, intervalMs = 5 } = {}) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    if (predicate()) return;
    if (Date.now() >= deadline) throw new Error("waitFor: the condition never became true");
    await delay(intervalMs);
  }
}

// --- minimal DOM double ----------------------------------------------------------
// Only the DOM APIs app.mjs and card.mjs use: createElement, createTextNode,
// appendChild, removeChild, firstChild, the textContent setter, lang, plus
// getElementById, dataset, value, type, hidden, focus and an event listener,
// so the real page wiring is driven without a browser.

class DomText {
  constructor(data) {
    this.nodeType = 3;
    this._data = String(data);
    this.parentNode = null;
  }
  get textContent() {
    return this._data;
  }
}

class DomElement {
  constructor(tagName, doc) {
    this.nodeType = 1;
    this.tagName = tagName.toUpperCase();
    this.ownerDocument = doc;
    this.childNodes = [];
    this.parentNode = null;
    this.dataset = {};
    this.lang = "";
    this.value = "";
    this.type = "";
    this.hidden = false;
    this.id = "";
    this.listeners = new Map();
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
    if (value !== "") this.appendChild(new DomText(value));
  }
  addEventListener(type, handler) {
    const handlers = this.listeners.get(type) ?? [];
    handlers.push(handler);
    this.listeners.set(type, handlers);
  }
  /** Fire the listeners for `type`; return the (preventable) event. */
  dispatch(type, extra = {}) {
    const event = {
      type,
      defaultPrevented: false,
      preventDefault: () => {
        event.defaultPrevented = true;
      },
      ...extra,
    };
    for (const handler of this.listeners.get(type) ?? []) handler(event);
    return event;
  }
  focus() {
    this.ownerDocument.activeElement = this;
  }
}

/** The page web/index.html provides, as far as app.mjs needs it. */
function makePage() {
  const elements = new Map();
  const doc = {
    activeElement: null,
    createElement: (tagName) => new DomElement(tagName, doc),
    createTextNode: (data) => new DomText(data),
    getElementById: (id) => elements.get(id) ?? null,
  };
  const add = (id, tagName, props = {}) => {
    const el = new DomElement(tagName, doc);
    el.id = id;
    Object.assign(el, props);
    elements.set(id, el);
    return el;
  };
  return {
    doc,
    elements,
    form: add("lookup-form", "form"),
    input: add("phrase", "input", { lang: "ru" }),
    status: add("status", "p"),
    result: add("result", "div"),
    retry: add("retry", "button", { hidden: true }),
    copyStatus: add("copy-status", "p"),
    exampleTighten: add("example-tighten-screws", "button", {
      lang: "ru",
      textContent: TIGHTEN_SCREWS,
    }),
    exampleLaundry: add("example-dirty-laundry", "button", {
      lang: "ru",
      textContent: DIRTY_LAUNDRY,
    }),
  };
}

/** Submit through the page's real form listener; assert it is driven in JS. */
function submitOnPage(page, phrase) {
  page.input.value = phrase;
  const event = page.form.dispatch("submit");
  assert.equal(event.defaultPrevented, true, "the page drives the lookup itself");
}

/** Press Enter in the phrase field; `extra` carries repeat/isComposing. */
function pressEnter(page, extra = {}) {
  return page.input.dispatch("keydown", { key: "Enter", ...extra });
}

// --- tree helpers -------------------------------------------------------------------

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

const copyButtons = (page) =>
  elementsWithTag(page.result, "BUTTON").filter((node) =>
    node.textContent.startsWith("Copy ")
  );

// --- transport doubles ----------------------------------------------------------------

const frame = (event, data) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;

/**
 * A real Response body carrying Content-Type: text/event-stream whose frames
 * are enqueued on demand, so a test can hold a terminal frame back (AC7),
 * close a stream after a preview (the interruption case) or deliver a
 * reviewed-only miss inline.
 */
function sseStream() {
  let controller = null;
  const stream = new ReadableStream({
    start(c) {
      controller = c;
    },
  });
  const encoder = new TextEncoder();
  return {
    response: new Response(stream, {
      status: 200,
      headers: { "content-type": "text/event-stream" },
    }),
    push(text) {
      controller.enqueue(encoder.encode(text));
    },
    close() {
      controller.close();
    },
  };
}

/**
 * An injected fetch that records every lookup (method, path, parsed phrase)
 * and answers each with what `respond` returns.
 */
function fetchRecorder(respond) {
  const calls = [];
  const fetchImpl = (url, init) => {
    const call = {
      url,
      method: init?.method,
      phrase: JSON.parse(init.body).phrase,
    };
    calls.push(call);
    call.response = respond(call, calls.length);
    return call.response;
  };
  return { calls, fetchImpl };
}

/** A clipboard double recording every phrase written to it. */
function clipboardDouble() {
  const written = [];
  const state = { mode: "ok" };
  const writeText = (phrase) => {
    written.push(phrase);
    return state.mode === "ok" ? Promise.resolve() : Promise.reject(new Error("Clipboard denied."));
  };
  return { written, writeText, state };
}

// --- tests --------------------------------------------------------------------------------

describe("example buttons (AC1)", () => {
  it("fill the field with the exact seed phrase and make zero requests", () => {
    const page = makePage();
    const recorder = fetchRecorder(() => new Response("", { status: 200 }));
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    for (const [button, phrase] of [
      [page.exampleTighten, TIGHTEN_SCREWS],
      [page.exampleLaundry, DIRTY_LAUNDRY],
    ]) {
      button.dispatch("click");
      assert.equal(page.input.value, phrase, "the exact seed phrase fills the field");
      assert.equal(page.doc.activeElement, page.input, "the field takes focus");
    }
    assert.equal(recorder.calls.length, 0, "an example activation makes no request");
  });

  it("Enter after an example starts exactly one lookup for that phrase", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("complete", STORED_COMPLETE));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    page.exampleTighten.dispatch("click");
    assert.equal(recorder.calls.length, 0);
    pressEnter(page);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(recorder.calls.length, 1, "Enter starts exactly one lookup");
    assert.deepEqual(
      recorder.calls.map((call) => [call.method, call.url, call.phrase]),
      [["POST", "/api/v1/lookups", TIGHTEN_SCREWS]]
    );
  });
});

describe("native form submission (AC2, AC6)", () => {
  it("Enter in the field and the Look up submit both run one submission", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("complete", STORED_COMPLETE));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    // Enter in the field routes through the same form submit handler.
    page.input.value = DIRTY_LAUNDRY;
    const keydown = pressEnter(page);
    assert.equal(keydown.defaultPrevented, true, "the page handles Enter itself");
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(recorder.calls.length, 1);
    assert.equal(recorder.calls[0].phrase, DIRTY_LAUNDRY);

    // The native form submit (the Look up button) runs the same handler.
    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => recorder.calls.length === 2);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(recorder.calls[1].phrase, TIGHTEN_SCREWS);
  });

  it("a held Enter auto-repeats without stacking lookups or aborting the running one", async () => {
    const page = makePage();
    // The lookup stays pending (no terminal frame yet), which is exactly when
    // a held key's auto-repeat keydowns arrive.
    const stream = sseStream();
    stream.push(frame("accepted", ACCEPTED));
    const recorder = fetchRecorder(() => stream.response);
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    page.input.value = DIRTY_LAUNDRY;
    pressEnter(page);
    await waitFor(() => recorder.calls.length === 1, { timeoutMs: 1000 });
    for (let i = 0; i < 3; i += 1) {
      const repeat = pressEnter(page, { repeat: true });
      assert.equal(repeat.defaultPrevented, true, "the page still swallows repeat Enters");
    }
    assert.equal(recorder.calls.length, 1, "auto-repeat adds no lookup and aborts none");

    // The original lookup is untouched: its terminal frame still completes it.
    stream.push(frame("complete", STORED_COMPLETE));
    stream.close();
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.deepEqual(
      recorder.calls.map((call) => call.phrase),
      [DIRTY_LAUNDRY],
      "only the first keypress of the hold submitted"
    );
  });

  it("Enter that confirms an IME composition does not submit", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("complete", STORED_COMPLETE));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    page.input.value = "закру";
    const composing = pressEnter(page, { isComposing: true });
    assert.equal(composing.defaultPrevented, false, "the composition keeps its Enter");
    assert.equal(recorder.calls.length, 0, "a composing Enter makes no request");

    // The genuine submission after the composition still works, once.
    page.input.value = TIGHTEN_SCREWS;
    pressEnter(page);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(recorder.calls.length, 1, "the real Enter submits exactly one lookup");
    assert.equal(recorder.calls[0].phrase, TIGHTEN_SCREWS);
  });

  it("a blank submission is refused without a request", () => {
    const page = makePage();
    const recorder = fetchRecorder(() => new Response("", { status: 200 }));
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    page.input.value = "   ";
    page.form.dispatch("submit");
    assert.equal(page.status.textContent, "Enter a Russian phrase first.");
    assert.equal(recorder.calls.length, 0);
  });

  it("the field stays editable and keeps its current value on settlement", async () => {
    const page = makePage();
    const calls = [];
    bindLookupPage(page.doc, {
      lookupImpl: (phrase, options) => {
        const call = { phrase, options };
        call.promise = new Promise((resolve, reject) => {
          call.resolve = resolve;
          call.reject = reject;
        });
        calls.push(call);
        return call.promise;
      },
    });

    submitOnPage(page, DIRTY_LAUNDRY);
    assert.equal(calls.length, 1);
    // The writer edits the field while the request is pending.
    page.input.value = "свежевыкатанная правда";
    page.input.dispatch("input");
    assert.equal(page.input.value, "свежевыкатанная правда", "the field stayed editable");

    calls[0].options.onEvent("accepted", ACCEPTED);
    calls[0].resolve({ card: SEED_CARD, servedFrom: "stored" });
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(
      page.input.value,
      "свежевыкатанная правда",
      "settlement preserves the field's current value, including the pending edit"
    );
  });
});

describe("preview then completion of generated.sse (AC7)", () => {
  it("displays a Copy-free preview while the terminal frame is held, then the completed card", async () => {
    const page = makePage();
    const [head, tail] = gateAtComplete(GENERATED_SSE);
    const stream = sseStream();
    const recorder = fetchRecorder(() => {
      stream.push(head); // accepted + preview; the complete frame is held
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, "делать из мухи слона");

    // The provisional preview is visible while the terminal frame is held.
    await waitFor(() => page.result.dataset.state === "provisional");
    await waitFor(() =>
      page.status.textContent === "Provisional result — waiting for the completed card."
    );
    assert.ok(
      page.result.textContent.includes(GENERATED_PREVIEW.meaning),
      "the interpreted meaning is shown"
    );
    assert.ok(
      page.result.textContent.includes(GENERATED_PREVIEW.variant.phrase),
      "the provisional variant is shown"
    );
    assert.ok(
      page.result.textContent.includes("Provisional"),
      "the preview is marked provisional"
    );
    assert.equal(copyButtons(page).length, 0, "the preview supplies no Copy controls");
    assert.equal(recorder.calls.length, 1, "holding the terminal frame made no second request");

    // Release the terminal frame: the completed card replaces the preview.
    stream.push(tail);
    stream.close();
    await waitFor(() => page.status.textContent === "Lookup complete.");

    assert.equal(page.result.dataset.state, undefined, "the provisional state is gone");
    const text = page.result.textContent;
    assert.ok(text.includes(GENERATED_COMPLETE.card.content.source.phrase), "the source phrase");
    for (const target of GENERATED_COMPLETE.card.content.targets) {
      for (const variant of target.variants) {
        assert.ok(text.includes(variant.phrase), `variant ${variant.phrase} is displayed`);
        assert.ok(text.includes(variant.example), "the variant example is displayed");
      }
      for (const warning of target.warnings) {
        assert.ok(text.includes(warning.phrase), `warning ${warning.phrase} is displayed`);
      }
    }
    // Every completed variant carries one keyboard-operable Copy control
    // whose accessible name identifies its language and one-based rank.
    const buttons = copyButtons(page);
    const expectedLabels = GENERATED_COMPLETE.card.content.targets.flatMap((target) =>
      target.variants.map(
        (_variant, rank) =>
          `Copy ${target.language === "de" ? "German" : "English"} variant ${rank + 1}`
      )
    );
    assert.deepEqual(
      buttons.map((button) => button.textContent),
      expectedLabels,
      "one named Copy control per completed variant, in rank order"
    );
    for (const button of buttons) {
      assert.equal(button.type, "button", "the Copy control is a native button");
    }
  });
});

describe("reviewed-only miss (AC8)", () => {
  it("shows the exact coverage message, retains the input and hides Retry", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("lookup_error", REVIEWED_ONLY_ERROR));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, "зубров не пахать");
    await waitFor(() => page.status.textContent.startsWith("Lookup failed: "));

    assert.ok(
      page.status.textContent.includes(REVIEWED_ONLY_ERROR.message),
      `the coverage message appears verbatim, got:\n${page.status.textContent}`
    );
    assert.equal(page.input.value, "зубров не пахать", "the query stays in the field");
    assert.equal(page.retry.hidden, true, "a non-retryable miss offers no Retry");
    assert.equal(page.result.textContent, "", "no provisional or completed display remains");
  });
});

describe("interruption after preview and manual retry (AC9)", () => {
  it("clears the preview, keeps the input, and retries only on an explicit activation", async () => {
    const page = makePage();
    // The first stream delivers accepted + preview and is then held open, so
    // the test observes the visible preview before the stream closes without
    // a terminal event (the interruption).
    let first = null;
    const recorder = fetchRecorder((_call, n) => {
      if (n === 1) {
        first = sseStream();
        first.push(frame("accepted", ACCEPTED));
        first.push(frame("preview", GENERATED_PREVIEW));
        return first.response;
      }
      // The retry succeeds with the stored card.
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("complete", STORED_COMPLETE));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => page.result.dataset.state === "provisional");
    assert.ok(
      page.result.textContent.includes(GENERATED_PREVIEW.meaning),
      "the preview is visible before the interruption"
    );
    first.close();
    await waitFor(() => page.retry.hidden === false, { timeoutMs: 3000 });

    // The retryable (eof) failure cleared the preview and preserved the input.
    assert.equal(page.result.textContent, "", "the preview cleared on the failure");
    assert.equal(page.result.dataset.state, undefined);
    assert.equal(page.input.value, DIRTY_LAUNDRY, "the failed phrase stays in the field");
    assert.ok(page.status.textContent.startsWith("Lookup failed: "), "the status explains");
    assert.equal(recorder.calls.length, 1, "nothing replays the request automatically");
    await delay(25);
    assert.equal(recorder.calls.length, 1, "and nothing replays it after a beat");

    // Retry focuses the field and starts exactly one fresh lookup.
    page.retry.dispatch("click");
    assert.equal(page.doc.activeElement, page.input, "Retry moves focus to the field");
    assert.equal(page.retry.hidden, true, "Retry clears at the retry submission");
    await waitFor(() => recorder.calls.length === 2);
    assert.equal(recorder.calls[1].phrase, DIRTY_LAUNDRY, "the failed phrase is retried once");
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.ok(
      page.result.textContent.includes(SEED_CARD.content.source.phrase),
      "the retried lookup renders its card"
    );
  });

  it("offers Retry for a retryable typed HTTP failure and not for a non-retryable one", async () => {
    const page = makePage();
    const recorder = fetchRecorder((_call, n) =>
      n === 1
        ? Response.json(
            { code: "busy", message: "The backend is busy.", retryable: true },
            { status: 503 }
          )
        : Response.json(
            { code: "invalid_request", message: "Invalid phrase.", retryable: false },
            { status: 400 }
          )
    );
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => page.retry.hidden === false);
    assert.ok(page.status.textContent.includes("The backend is busy."));
    assert.equal(page.input.value, DIRTY_LAUNDRY);

    // The next submission clears Retry; a non-retryable failure keeps it hidden.
    submitOnPage(page, "зубров не пахать");
    assert.equal(page.retry.hidden, true, "the next submission clears Retry");
    await waitFor(() => page.status.textContent.includes("Invalid phrase."));
    assert.equal(page.retry.hidden, true, "a non-retryable HTTP failure offers no Retry");
  });

  it("hides a stale Retry once the field is edited away from the failed phrase", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("preview", GENERATED_PREVIEW));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => page.retry.hidden === false);
    page.input.value = TIGHTEN_SCREWS;
    page.input.dispatch("input");
    assert.equal(page.retry.hidden, true, "editing away from the phrase hides Retry");
  });

  it("hides a stale Retry when an example fills the field after the failure", async () => {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("preview", GENERATED_PREVIEW));
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => page.retry.hidden === false);
    // Assigning the field's value fires no input event, so the example path
    // must invalidate Retry itself.
    page.exampleTighten.dispatch("click");
    assert.equal(page.input.value, TIGHTEN_SCREWS, "the example fills the field");
    assert.equal(page.retry.hidden, true, "the example hides Retry for the old phrase");

    page.retry.dispatch("click");
    await delay(25);
    assert.equal(recorder.calls.length, 1, "the stale Retry starts no request");
  });

  it("offers no Retry when an example replaces the phrase while the lookup is pending", async () => {
    const page = makePage();
    const calls = [];
    const lookupImpl = (phrase, options) => {
      const call = { phrase, options };
      call.promise = new Promise((resolve, reject) => {
        call.reject = reject;
      });
      calls.push(call);
      return call.promise;
    };
    bindLookupPage(page.doc, { lookupImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    calls[0].options.onEvent("preview", GENERATED_PREVIEW);
    await waitFor(() => page.result.dataset.state === "provisional");

    // The writer picks another example while the request is pending, and the
    // lookup then fails retryably: the field no longer shows the failed
    // phrase, so no Retry may be offered for it.
    page.exampleTighten.dispatch("click");
    calls[0].reject(new InterruptedLookupError());
    await delay(25);

    assert.ok(page.status.textContent.startsWith("Lookup failed: "), "the failure explains");
    assert.equal(page.input.value, TIGHTEN_SCREWS);
    assert.equal(page.retry.hidden, true, "the failure for another phrase offers no Retry");

    page.retry.dispatch("click");
    await delay(25);
    assert.equal(calls.length, 1, "and its activation starts no request");
  });
});

describe("supersession (AC10)", () => {
  /** A controlled lookupImpl: every call is held until the test settles it. */
  function controlledLookup() {
    const calls = [];
    const lookupImpl = (phrase, options) => {
      const call = { phrase, options };
      call.promise = new Promise((resolve, reject) => {
        call.resolve = resolve;
        call.reject = reject;
      });
      calls.push(call);
      return call.promise;
    };
    return { calls, lookupImpl };
  }

  it("late events and a late abort rejection from a superseded request change nothing", async () => {
    const page = makePage();
    const { calls, lookupImpl } = controlledLookup();
    bindLookupPage(page.doc, { lookupImpl });

    // A is pending with a visible preview …
    submitOnPage(page, DIRTY_LAUNDRY);
    calls[0].options.onEvent("accepted", ACCEPTED);
    calls[0].options.onEvent("preview", GENERATED_PREVIEW);
    await waitFor(() => page.result.dataset.state === "provisional");

    // … when B is submitted: A's own controller is aborted, B is current.
    submitOnPage(page, "делать из мухи слона");
    assert.equal(calls[0].options.signal.aborted, true, "A's signal is aborted");
    assert.equal(calls[1].options.signal.aborted, false, "B is live");
    assert.equal(page.result.textContent, "", "A's preview cleared on submission");
    assert.equal(page.status.textContent, "Looking up…");

    // B completes alone.
    calls[1].options.onEvent("accepted", ACCEPTED);
    calls[1].options.onEvent("preview", GENERATED_PREVIEW);
    calls[1].resolve({ card: SEED_CARD, servedFrom: "stored" });
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    const afterB = page.result.textContent;
    assert.ok(afterB.includes(SEED_CARD.content.source.phrase), "B's card is displayed");

    // A's late frames and its abort rejection land now; none may repaint.
    calls[0].options.onEvent("accepted", ACCEPTED);
    calls[0].options.onEvent("preview", {
      meaning: "A late provisional meaning.",
      language: "de",
      variant: {
        phrase: "eine späte Probe",
        register: "late",
        closenessNote: "Late.",
        example: "Spät.",
      },
    });
    calls[0].options.onEvent("complete", { card: SEED_CARD, servedFrom: "generated" });
    calls[0].options.onEvent("future_event", { anything: true });
    calls[0].reject(new Error("The lookup was cancelled."));
    await delay(25);

    assert.equal(page.status.textContent, "Lookup complete (stored card).", "B owns the status");
    assert.equal(page.result.textContent, afterB, "B owns the result");
    assert.ok(!page.result.textContent.includes("A late provisional meaning"));
  });

  it("a superseded request that settles late with a card cannot repaint", async () => {
    const page = makePage();
    const { calls, lookupImpl } = controlledLookup();
    bindLookupPage(page.doc, { lookupImpl });

    submitOnPage(page, DIRTY_LAUNDRY);
    submitOnPage(page, "делать из мухи слона");
    calls[1].resolve({ card: SEED_CARD, servedFrom: "stored" });
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");

    // A resolves late with a different card: the identity guard drops it.
    calls[0].resolve({
      card: { ...SEED_CARD, content: { ...SEED_CARD.content, meaning: "A late meaning." } },
      servedFrom: "generated",
    });
    await delay(25);

    assert.equal(page.status.textContent, "Lookup complete (stored card).");
    assert.ok(page.result.textContent.includes(SEED_CARD.content.meaning));
    assert.ok(!page.result.textContent.includes("A late meaning."));
  });
});

describe("Copy controls (AC4, AC5, AC6)", () => {
  /** Bind a page whose single lookup answers with the stored completion. */
  function pageWithStoredCard(writeText) {
    const page = makePage();
    const recorder = fetchRecorder(() => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(frame("complete", STORED_COMPLETE));
      stream.close();
      return stream.response;
    });
    const options = { fetchImpl: recorder.fetchImpl };
    if (writeText !== undefined) options.writeText = writeText;
    bindLookupPage(page.doc, options);
    return { page, recorder };
  }

  it("copies a selected variant's exact phrase and announces success on the live region", async () => {
    const clipboard = clipboardDouble();
    const { page } = pageWithStoredCard(clipboard.writeText);

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");

    const buttons = copyButtons(page);
    assert.equal(buttons.length, 6, "one Copy control per completed variant");
    const firstGerman = buttons[0];
    assert.equal(firstGerman.textContent, "Copy German variant 1");
    firstGerman.focus();
    firstGerman.dispatch("click");

    await waitFor(() => page.copyStatus.textContent === "Copied to clipboard.");
    assert.deepEqual(clipboard.written, ["die Daumenschrauben anziehen"], "the exact phrase");
    assert.equal(
      page.doc.activeElement,
      firstGerman,
      "focus stays on the activated button while its card is displayed"
    );

    // A different variant sends its own exact phrase.
    const secondEnglish = buttons.find((button) => button.textContent === "Copy English variant 2");
    secondEnglish.dispatch("click");
    await waitFor(() => clipboard.written.length === 2);
    assert.deepEqual(clipboard.written, [
      "die Daumenschrauben anziehen",
      "to crack down",
    ]);
  });

  it("announces the failure when the clipboard write rejects", async () => {
    const clipboard = clipboardDouble();
    clipboard.state.mode = "fail";
    const { page } = pageWithStoredCard(clipboard.writeText);

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");

    copyButtons(page)[0].dispatch("click");
    await waitFor(() => page.copyStatus.textContent === "Could not copy to clipboard.");
    assert.deepEqual(clipboard.written, ["die Daumenschrauben anziehen"]);
  });

  it("announces the failure when the clipboard API is unavailable", async () => {
    // No writeText is injected and Node exposes no navigator.clipboard, so
    // the default clipboard write rejects as unavailable.
    assert.equal(globalThis.navigator?.clipboard, undefined, "no clipboard API in this runtime");
    const { page } = pageWithStoredCard(undefined);

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");

    copyButtons(page)[0].dispatch("click");
    await waitFor(() => page.copyStatus.textContent === "Could not copy to clipboard.");
  });

  it("ignores late clipboard feedback after the card has been replaced", async () => {
    const page = makePage();
    let resolveCopy = null;
    const writeText = () =>
      new Promise((resolve) => {
        resolveCopy = resolve;
      });
    // The first lookup renders the stored card; the second renders a newer
    // card, which replaces the first while its clipboard write is pending.
    const recorder = fetchRecorder((_call, n) => {
      const stream = sseStream();
      stream.push(frame("accepted", ACCEPTED));
      stream.push(
        frame(
          "complete",
          n === 1
            ? STORED_COMPLETE
            : {
                card: {
                  ...SEED_CARD,
                  content: { ...SEED_CARD.content, meaning: "A newer card." },
                },
                servedFrom: "generated",
              }
        )
      );
      stream.close();
      return stream.response;
    });
    bindLookupPage(page.doc, { fetchImpl: recorder.fetchImpl, writeText });

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    copyButtons(page)[0].dispatch("click");
    assert.equal(resolveCopy !== null, true, "the clipboard write is pending");

    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => recorder.calls.length === 2);
    await waitFor(() => page.status.textContent === "Lookup complete.");
    assert.ok(page.result.textContent.includes("A newer card."), "the newer card is displayed");

    resolveCopy();
    await delay(25);
    assert.equal(page.copyStatus.textContent, "", "the late feedback is ignored");
  });

  it("drops copy feedback that settled while its card was still displayed", async () => {
    const clipboard = clipboardDouble();
    const { page } = pageWithStoredCard(clipboard.writeText);

    submitOnPage(page, TIGHTEN_SCREWS);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    copyButtons(page)[0].dispatch("click");
    await waitFor(() => page.copyStatus.textContent === "Copied to clipboard.");

    // The card is replaced by the next lookup: the announcement it carried
    // must not appear to belong to the new display.
    submitOnPage(page, DIRTY_LAUNDRY);
    await waitFor(() => page.status.textContent === "Lookup complete (stored card).");
    assert.equal(
      page.copyStatus.textContent,
      "",
      "copy feedback does not survive the card it came from"
    );
  });
});

describe("renderCard copy contract (card.mjs)", () => {
  it("renders without Copy controls for two-argument callers", () => {
    const doc = {
      createElement: (tagName) => new DomElement(tagName, doc),
      createTextNode: (data) => new DomText(data),
    };
    const container = doc.createElement("div");
    renderCard(container, SEED_CARD);
    assert.equal(elementsWithTag(container, "BUTTON").length, 0, "no Copy controls");
    assert.ok(container.textContent.includes(SEED_CARD.content.source.phrase));
  });
});