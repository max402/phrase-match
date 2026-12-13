// Phrase Match browser companion app module (T-015).
//
// Wires the page (web/index.html) to the existing browser modules:
//
//   lookup(phrase, {signal, onEvent})   — web/lookup-client.mjs
//   renderPreview(container, preview)   — web/card.mjs
//   renderCard(container, card)         — web/card.mjs
//
// Submission rules, per the ticket and poc-plan §4 ("The clients cancel
// superseded or dismissed lookups, ignore stale events, and allow explicit
// resubmission. No automatic replay."):
//
// - Every submission gets its own identity (a monotonic id) and its own
//   AbortController. Submitting again supersedes the in-flight lookup: its
//   controller is aborted, which cancels the POST through the proxy and
//   closes the upstream stream.
// - Every event and error update is guarded by the active identity: a
//   superseded response — one whose frames are already in flight or whose
//   rejection lands late — cannot repaint the current result, because its id
//   is no longer the active one.
// - `preview` renders the provisional display; `complete` replaces it with
//   the persisted card; `lookup_error` clears the provisional display and
//   presents the error. Unknown event names are ignored (forward
//   compatibility).
// - A failure keeps its details in the page's one status region: the detailed
//   message is the *last* thing written there, so the backend's explanation,
//   the unknown-phrase explanation and the redirect guidance all stay on
//   screen instead of being overwritten by a bare "Lookup failed." #status is
//   the only live region, so a second error element would only duplicate it.
// - A 307/308 from the backend reaches the caller as a redirect the lookup
//   client deliberately did not replay (the companion proxy forwards the
//   redirect as-is). Chrome's native fetch reports it as an opaqueredirect
//   response with status 0; other native fetch implementations report the
//   redirect status itself. Both are rendered as the same useful redirect
//   error instead of a bare "HTTP 0".
//
// The module is import-safe in Node: createSession() and startFromDocument()
// are exported for the tests in web/server.test.mjs, and nothing touches the
// DOM until startFromDocument() is handed a document or the module finds one
// in globalThis.

import { AbortLookupError, HttpLookupError, StreamLookupError, lookup } from "./lookup-client.mjs";
import { renderCard, renderPreview } from "./card.mjs";

/**
 * The supersession-safe submission controller.
 *
 * @param {object} [view] UI callbacks, all optional:
 *   setStatus(text), showPreview(preview), showCard(card), clearResult().
 *   Every message the user has to read — including each failure's detailed
 *   explanation — goes through setStatus, because the page has exactly one
 *   live region and a second write would erase the first.
 * @param {typeof lookup} [lookupImpl=lookup] Injected lookup (tests).
 * @returns {{submit: (phrase: string) => Promise<void>}}
 */
export function createSession({
  lookupImpl = lookup,
  setStatus = () => {},
  showPreview = () => {},
  showCard = () => {},
  clearResult = () => {},
} = {}) {
  let activeId = 0;
  let activeController = null;

  /** A failure keeps its details in the page's one status region. */
  const fail = (detail) => setStatus(`Lookup failed: ${detail}`);

  async function submit(phrase) {
    // Each submission gets its own identity and its own AbortController;
    // the previous in-flight lookup is superseded and cancelled.
    const id = ++activeId;
    activeController?.abort();
    const controller = new AbortController();
    activeController = controller;

    clearResult();
    setStatus("Looking up…");

    try {
      await lookupImpl(phrase, {
        signal: controller.signal,
        onEvent: (name, data) => {
          // Guard every event update by the active identity: a superseded
          // response cannot repaint the current result.
          if (id !== activeId) return;
          switch (name) {
            case "accepted":
              setStatus("Looking up…");
              break;
            case "preview":
              setStatus("Provisional result — waiting for the completed card.");
              showPreview(data);
              break;
            case "complete":
              // Replace the provisional display with the persisted card
              // (renderCard clears the container first).
              showCard(data.card);
              setStatus(
                data.servedFrom === "stored"
                  ? "Lookup complete (stored card)."
                  : "Lookup complete."
              );
              break;
            case "lookup_error":
              // Clear the provisional display and present the error. This is
              // this submission's last status write: the rejection that
              // follows the terminal event is the same failure, reported
              // twice, and the catch below leaves it alone.
              clearResult();
              fail(formatStreamError(data));
              break;
            default:
              // Unknown event names are ignored (forward compatibility).
              break;
          }
        },
      });
    } catch (error) {
      // Guard every error update by the active identity too: the abort of a
      // superseded lookup rejects, and its rejection must not touch the UI
      // the newer submission owns.
      if (id !== activeId) return;
      if (error instanceof AbortLookupError) {
        setStatus("Lookup cancelled.");
        return;
      }
      if (error instanceof StreamLookupError) {
        // The terminal `lookup_error` event already cleared the provisional
        // display and wrote its detailed message into the status region. This
        // rejection is the same failure reported twice, so nothing is written
        // over the explanation the user needs to read.
        return;
      }
      if (error instanceof HttpLookupError && REDIRECT_STATUSES.has(error.status)) {
        // A 307/308 the client refused to replay, seen at the caller: native
        // fetch reports it as an opaqueredirect response with status 0, or as
        // the redirect status itself. Both mean the same thing, and the POST
        // was not replayed either way.
        clearResult();
        fail(redirectMessage(error.status));
        return;
      }
      clearResult();
      fail(error instanceof Error && error.message !== "" ? error.message : "The lookup failed.");
    }
  }

  return { submit };
}

/**
 * The HTTP statuses that mean "the backend redirected and the client did not
 * replay the POST": 307 and 308 as the response status, and 0 for the
 * opaqueredirect response a native fetch reports instead of either.
 */
const REDIRECT_STATUSES = new Set([0, 307, 308]);

/** The redirect explanation shown to the user for those statuses. */
function redirectMessage(status) {
  const seen = status === 0 ? "HTTP 307 or 308" : `HTTP ${status}`;
  return (
    `The backend answered the lookup with a redirect (${seen}). The browser ` +
    "did not resend the request — check that the backend (PHRASEMATCH_BASE_URL) " +
    "is running and not redirecting the lookup route."
  );
}

/** Present a terminal `lookup_error` payload ({code, message, retryable}). */
function formatStreamError(data) {
  const message =
    typeof data?.message === "string" && data.message !== "" ? data.message : "The lookup failed.";
  const code = typeof data?.code === "string" ? data.code : "lookup_error";
  const retry = data?.retryable === true ? " This can be retried." : "";
  return `${message} (${code}.${retry})`;
}

/**
 * Wire the session to the real page elements of web/index.html. Exported so
 * that web/server.test.mjs can drive the actual form wiring against a DOM
 * double: which element each message lands in is this function's choice, and
 * the tests must see it.
 *
 * @param {Document} doc The document holding the page elements.
 * @param {object} [options]
 * @param {typeof lookup} [options.lookupImpl] Injected lookup, for tests; the
 *   page itself uses the real one.
 */
export function startFromDocument(doc, { lookupImpl } = {}) {
  const form = doc.getElementById("lookup-form");
  const input = doc.getElementById("phrase");
  const status = doc.getElementById("status");
  const result = doc.getElementById("result");
  if (form === null || input === null || status === null || result === null) return;

  const session = createSession({
    lookupImpl,
    setStatus: (text) => {
      status.textContent = text;
    },
    showPreview: (preview) => {
      result.dataset.state = "provisional";
      renderPreview(result, preview);
    },
    showCard: (card) => {
      delete result.dataset.state;
      renderCard(result, card);
    },
    clearResult: () => {
      delete result.dataset.state;
      while (result.firstChild !== null) result.removeChild(result.firstChild);
    },
  });

  form.addEventListener("submit", (event) => {
    event.preventDefault();
    const phrase = input.value;
    if (phrase.trim() === "") {
      status.textContent = "Enter a Russian phrase first.";
      return;
    }
    session.submit(phrase);
  });
}

// Import-safe in Node: only wire the page when a document with the page's
// elements exists.
if (globalThis.document != null && typeof globalThis.document.getElementById === "function") {
  startFromDocument(globalThis.document);
}