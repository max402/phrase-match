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
// - A 307/308 from the backend reaches the browser's fetch as an
//   opaqueredirect response with status 0 and an empty body (the lookup
//   client deliberately does not replay the POST, and the companion proxy
//   forwards the redirect as-is). That surfaces as an HttpLookupError with
//   status 0, which is rendered as a useful redirect error instead of a
//   bare "HTTP 0".
//
// The module is import-safe in Node: createSession() is exported for the
// tests in web/server.test.mjs and touches no DOM until startFromDocument()
// finds the page elements.

import { AbortLookupError, HttpLookupError, StreamLookupError, lookup } from "./lookup-client.mjs";
import { renderCard, renderPreview } from "./card.mjs";

/**
 * The supersession-safe submission controller.
 *
 * @param {object} [view] UI callbacks, all optional:
 *   setStatus(text), showPreview(preview), showCard(card),
 *   clearResult(), showError(text).
 * @param {typeof lookup} [lookupImpl=lookup] Injected lookup (tests).
 * @returns {{submit: (phrase: string) => Promise<void>}}
 */
export function createSession({
  lookupImpl = lookup,
  setStatus = () => {},
  showPreview = () => {},
  showCard = () => {},
  clearResult = () => {},
  showError = () => {},
} = {}) {
  let activeId = 0;
  let activeController = null;

  async function submit(phrase) {
    // Each submission gets its own identity and its own AbortController;
    // the previous in-flight lookup is superseded and cancelled.
    const id = ++activeId;
    activeController?.abort();
    const controller = new AbortController();
    activeController = controller;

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
              // Clear the provisional display and present the error.
              clearResult();
              showError(formatStreamError(data));
              setStatus("Lookup failed.");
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
        // display and presented the error; the rejection that follows it is
        // the same failure, so only the status is updated here.
        setStatus("Lookup failed.");
        return;
      }
      if (error instanceof HttpLookupError && error.status === 0) {
        // Native fetch reports a 307/308 redirect as an opaqueredirect
        // response with status 0; the POST was not replayed.
        clearResult();
        showError(
          "The backend answered the lookup with a redirect (HTTP 307 or 308). " +
            "The browser did not resend the request — check that the backend " +
            "(PHRASEMATCH_BASE_URL) is running and not redirecting the lookup route."
        );
        setStatus("Lookup failed.");
        return;
      }
      clearResult();
      showError(error instanceof Error && error.message !== "" ? error.message : "The lookup failed.");
      setStatus("Lookup failed.");
    }
  }

  return { submit };
}

/** Present a terminal `lookup_error` payload ({code, message, retryable}). */
function formatStreamError(data) {
  const message =
    typeof data?.message === "string" && data.message !== "" ? data.message : "The lookup failed.";
  const code = typeof data?.code === "string" ? data.code : "lookup_error";
  const retry = data?.retryable === true ? " This can be retried." : "";
  return `${message} (${code}.${retry})`;
}

/** Wire the exported session to the real page elements. */
function startFromDocument(doc) {
  const form = doc.getElementById("lookup-form");
  const input = doc.getElementById("phrase");
  const status = doc.getElementById("status");
  const result = doc.getElementById("result");
  if (form === null || input === null || status === null || result === null) return;

  const session = createSession({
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
    showError: (text) => {
      status.textContent = text;
    },
  });

  form.addEventListener("submit", (event) => {
    event.preventDefault();
    const phrase = input.value.trim();
    if (phrase === "") {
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