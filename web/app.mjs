// Phrase Match browser companion app module (T-015, extended by T-022).
//
// Wires the page (web/index.html) to the existing browser modules:
//
//   bindLookupPage(document, {lookupImpl, fetchImpl, writeText})  — this module
//   lookup(phrase, {signal, onEvent, fetchImpl})   — web/lookup-client.mjs
//   renderPreview(container, preview)              — web/card.mjs
//   renderCard(container, card, {onCopy})          — web/card.mjs
//
// Submission rules, per the ticket and poc-plan §4 ("The clients cancel
// superseded or dismissed lookups, ignore stale events, and allow explicit
// resubmission. No automatic replay."):
//
// - Every submission gets its own identity (a monotonic id) and its own
//   AbortController; the new request is set current before the previous
//   in-flight lookup is aborted, which cancels its POST through the proxy
//   and closes the upstream stream.
// - Every event callback and promise settlement is guarded by the active
//   identity: a superseded response — one whose frames are already in
//   flight or whose rejection or late settlement lands late — cannot
//   repaint the current result, because its id is no longer the active one.
// - `onEvent` drives the accepted and preview updates; the completed card
//   is rendered from the resolved promise, and terminal errors are handled
//   in the rejection path. Unknown event names are ignored (forward
//   compatibility).
// - A failure keeps its details in the page's one lookup status region:
//   the detailed message is the *last* thing written there, so the backend's
//   explanation, the reviewed-only coverage message, the unknown-phrase
//   explanation and the redirect guidance all stay on screen instead of
//   being overwritten by a bare "Lookup failed." #status is the only status
//   region; copy feedback has its own mounted polite live region.
// - A 307/308 from the backend reaches the caller as a redirect the lookup
//   client deliberately did not replay (the companion proxy forwards the
//   redirect as-is). Chrome's native fetch reports it as an opaqueredirect
//   response with status 0; other native fetch implementations report the
//   redirect status itself. Both are rendered as the same useful redirect
//   error instead of a bare "HTTP 0".
// - Typed failures offer an explicit recovery (T-022): a `Retry` button is
//   offered for a typed HTTP or stream error whose envelope says
//   `retryable === true`, and for eof, transport and timeout failures. It
//   submits the failed phrase once through the same submission path, is
//   shown only while the field still holds that phrase, is cleared at the
//   next submission, and moves focus to the field when activated. Nothing
//   replays a request automatically.
//
// The module is import-safe in Node: createSession(), startFromDocument()
// and bindLookupPage() are exported for tests, and nothing touches the DOM
// until a document with the page's elements is handed in (browser startup
// binds the live document once, at the bottom of this module).

import {
  AbortLookupError,
  HttpLookupError,
  InterruptedLookupError,
  StreamLookupError,
  TimeoutLookupError,
  TransportLookupError,
  lookup,
} from "./lookup-client.mjs";
import { renderCard, renderPreview } from "./card.mjs";

/**
 * The supersession-safe submission controller.
 *
 * @param {object} [view] UI callbacks, all optional:
 *   setStatus(text), showPreview(preview), showCard(card), clearResult(),
 *   setRetry(phrase|null). Every message the user has to read — including
 *   each failure's detailed explanation — goes through setStatus, because
 *   the page has exactly one lookup status region.
 * @param {typeof lookup} [lookupImpl=lookup] Injected lookup (tests).
 * @param {typeof fetch} [fetchImpl] Injected fetch, forwarded to the
 *   lookup implementation when supplied.
 * @returns {{submit: (phrase: string) => Promise<void>}}
 */
export function createSession({
  lookupImpl = lookup,
  fetchImpl,
  setStatus = () => {},
  showPreview = () => {},
  showCard = () => {},
  clearResult = () => {},
  setRetry = () => {},
} = {}) {
  let activeId = 0;
  let activeController = null;

  /** A failure keeps its details in the page's one status region. */
  const fail = (detail) => setStatus(`Lookup failed: ${detail}`);

  /**
   * Present a terminal failure: clear any provisional display, write the
   * detailed explanation last, and offer the explicit Retry recovery for
   * the failed phrase when this failure is retryable.
   */
  function failWithRetry(error, phrase, detail) {
    clearResult();
    fail(detail);
    if (retryableFailure(error)) setRetry(phrase);
  }

  async function submit(phrase) {
    // Each submission gets its own identity and its own AbortController.
    // The new request is made current *before* the previous in-flight
    // lookup is aborted, so the abort's rejection is already guarded out
    // by the new identity.
    const id = ++activeId;
    const controller = new AbortController();
    const previous = activeController;
    activeController = controller;
    previous?.abort();

    // Clear the prior display on submission; the field keeps its current
    // value, including edits made while the request is pending.
    clearResult();
    setStatus("Looking up…");

    try {
      const lookupOptions = {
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
            // `complete` and `lookup_error` are settled from the promise
            // below (the resolved value and the typed rejection), and
            // unknown event names are ignored (forward compatibility).
            default:
              break;
          }
        },
      };
      if (fetchImpl !== undefined) lookupOptions.fetchImpl = fetchImpl;
      const result = await lookupImpl(phrase, lookupOptions);

      // Guard the settlement by the active identity: the resolution of a
      // superseded lookup cannot repaint the current result. The completed
      // card is rendered from this resolved promise, not from the event.
      if (id !== activeId) return;
      showCard(result?.card);
      setStatus(result?.servedFrom === "stored" ? "Lookup complete (stored card)." : "Lookup complete.");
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
        // The terminal `lookup_error` event is this typed rejection: its
        // message is presented verbatim (with its code) in the status
        // region, the provisional display is cleared, and a retryable
        // envelope offers the Retry button.
        failWithRetry(error, phrase, formatStreamError(error));
        return;
      }
      if (error instanceof HttpLookupError && REDIRECT_STATUSES.has(error.status)) {
        // A 307/308 the client refused to replay, seen at the caller: native
        // fetch reports it as an opaqueredirect response with status 0, or as
        // the redirect status itself. Both mean the same thing, and the POST
        // was not replayed either way. The redirect guidance is kept as-is
        // from T-015; a redirect carries no retry envelope, so no Retry.
        clearResult();
        fail(redirectMessage(error.status));
        return;
      }
      if (error instanceof HttpLookupError) {
        // A typed HTTP failure: the envelope's message is presented in the
        // status region, and a retryable envelope offers the Retry button.
        failWithRetry(error, phrase, formatStreamError(error));
        return;
      }
      if (
        error instanceof InterruptedLookupError ||
        error instanceof TransportLookupError ||
        error instanceof TimeoutLookupError
      ) {
        // eof / transport / timeout: the stream never delivered a terminal
        // event; the failure is always explicitly recoverable.
        failWithRetry(error, phrase, error.message);
        return;
      }
      clearResult();
      fail(error instanceof Error && error.message !== "" ? error.message : "The lookup failed.");
    }
  }

  return { submit };
}

/**
 * True when a typed failure offers the explicit Retry recovery: a typed
 * HTTP or stream error whose envelope says retryable === true, plus eof,
 * transport and timeout failures, which are always recoverable.
 */
function retryableFailure(error) {
  return (
    ((error instanceof StreamLookupError || error instanceof HttpLookupError) &&
      error.retryable === true) ||
    error instanceof InterruptedLookupError ||
    error instanceof TransportLookupError ||
    error instanceof TimeoutLookupError
  );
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

/** Present a terminal error payload ({code, message, retryable}). */
function formatStreamError(data) {
  const message =
    typeof data?.message === "string" && data.message !== "" ? data.message : "The lookup failed.";
  const code = typeof data?.code === "string" ? data.code : "lookup_error";
  const retry = data?.retryable === true ? " This can be retried." : "";
  return `${message} (${code}.${retry})`;
}

/** The clipboard write used when no `writeText` is injected. */
function defaultWriteText(phrase) {
  const clipboard = globalThis.navigator?.clipboard;
  if (clipboard == null || typeof clipboard.writeText !== "function") {
    return Promise.reject(new Error("The clipboard API is unavailable."));
  }
  return clipboard.writeText(phrase);
}

/**
 * Wire the page elements of web/index.html: the phrase form (Enter in the
 * field and the Look up button both run one submit handler), the example
 * buttons, the Retry recovery and the Copy controls of the completed card.
 * Exported so tests can bind an injected document; browser startup binds
 * the live document once.
 *
 * @param {Document} doc The document holding the page elements.
 * @param {object} [options]
 * @param {typeof lookup} [options.lookupImpl] Injected lookup, for tests;
 *   the page itself uses the real one.
 * @param {typeof fetch} [options.fetchImpl] Injected fetch, forwarded to
 *   the lookup implementation (tests).
 * @param {(phrase: string) => Promise<void>} [options.writeText] Clipboard
 *   write; defaults to calling the browser clipboard on activation.
 * @returns {void}
 */
export function bindLookupPage(doc, { lookupImpl = lookup, fetchImpl, writeText } = {}) {
  const form = doc.getElementById("lookup-form");
  const input = doc.getElementById("phrase");
  const status = doc.getElementById("status");
  const result = doc.getElementById("result");
  if (form === null || input === null || status === null || result === null) return;

  const retryButton = doc.getElementById("retry");
  const copyStatus = doc.getElementById("copy-status");

  // --- Retry state -----------------------------------------------------------
  // Retry is offered for the failed phrase and shown only while the field
  // still holds exactly that phrase. Every submission clears it, and anything
  // that moves the field off the failed phrase clears it too — typing *and*
  // example selection, because assigning input.value fires no input event.
  // A failure whose phrase the writer has already left behind is never stored
  // at all, so Retry can never submit a phrase the field does not display.
  let retryPhrase = null;

  /** Drop a Retry whose phrase is no longer the field's value. */
  function syncRetry() {
    if (retryPhrase !== null && input.value !== retryPhrase) retryPhrase = null;
    if (retryButton !== null) retryButton.hidden = retryPhrase === null;
  }

  const setRetry = (phrase) => {
    retryPhrase = phrase;
    syncRetry();
  };

  // --- Copy feedback ---------------------------------------------------------
  // A mounted polite live region carries copy feedback. Late clipboard
  // feedback is ignored once the card it was copied from has been replaced,
  // so a slow clipboard write cannot announce over a newer card. Focus is
  // never moved by a copy: the activated button keeps it.
  let displayGeneration = 0;
  const writeClipboard = writeText ?? defaultWriteText;

  function handleCopy(phrase) {
    const generation = displayGeneration;
    let feedback;
    try {
      feedback = Promise.resolve(writeClipboard(phrase));
    } catch (cause) {
      feedback = Promise.reject(cause);
    }
    feedback.then(
      () => {
        if (generation === displayGeneration && copyStatus !== null) {
          copyStatus.textContent = "Copied to clipboard.";
        }
      },
      () => {
        if (generation === displayGeneration && copyStatus !== null) {
          copyStatus.textContent = "Could not copy to clipboard.";
        }
      }
    );
  }

  const session = createSession({
    lookupImpl,
    fetchImpl,
    setRetry,
    setStatus: (text) => {
      status.textContent = text;
    },
    showPreview: (preview) => {
      result.dataset.state = "provisional";
      renderPreview(result, preview);
    },
    showCard: (card) => {
      displayGeneration += 1;
      delete result.dataset.state;
      renderCard(result, card, { onCopy: handleCopy });
    },
    clearResult: () => {
      displayGeneration += 1;
      delete result.dataset.state;
      while (result.firstChild !== null) result.removeChild(result.firstChild);
      // Copy feedback belongs to the card it was copied from: once that card
      // is gone the announcement goes with it, so it cannot appear to belong
      // to the next display. The generation guard above still drops the
      // clipboard writes that are still pending.
      if (copyStatus !== null) copyStatus.textContent = "";
    },
  });

  // --- One submission path ----------------------------------------------------
  // The form's submit event and Enter in the field both run this. The
  // original input string is passed for every nonblank submission; the
  // field stays editable during the lookup and keeps its current value.
  function runSubmit() {
    const phrase = input.value;
    if (phrase.trim() === "") {
      status.textContent = "Enter a Russian phrase first.";
      return;
    }
    setRetry(null);
    session.submit(phrase);
  }

  form.addEventListener("submit", (event) => {
    event.preventDefault();
    runSubmit();
  });

  // Enter in the field routes through the same handler; preventing the
  // default keeps the browser's implicit submission from running it twice.
  // Only a genuine submission keypress runs: an Enter that confirms an IME
  // composition belongs to the composition, and auto-repeat keydowns from a
  // held-down Enter must not stack lookups and abort the running one — the
  // first keydown of the hold submits, the repeats do nothing.
  input.addEventListener("keydown", (event) => {
    if (event.key !== "Enter") return;
    if (event.isComposing === true) return;
    event.preventDefault();
    if (event.repeat === true) return;
    runSubmit();
  });

  // Editing the field away from the failed phrase hides its stale Retry.
  input.addEventListener("input", syncRetry);

  // --- Retry recovery ----------------------------------------------------------
  if (retryButton !== null) {
    retryButton.addEventListener("click", () => {
      // Recheck the match before submitting: only a Retry whose phrase still
      // matches the field retries, and it goes through the one submission
      // path, so the focus moves to the field the phrase is looked up from.
      if (retryPhrase === null || input.value !== retryPhrase) {
        syncRetry();
        return;
      }
      input.focus();
      runSubmit();
    });
  }

  // --- Example phrases -----------------------------------------------------------
  // Each example button fills the field with its exact seed phrase (its own
  // visible label) and focuses the field. No lookup is made.
  for (const id of ["example-tighten-screws", "example-dirty-laundry"]) {
    const button = doc.getElementById(id);
    if (button === null) continue;
    button.addEventListener("click", () => {
      input.value = button.textContent;
      // Assigning value fires no input event, so the stale Retry is cleared
      // here: the example phrase is not the phrase Retry would submit.
      syncRetry();
      input.focus();
    });
  }
}

/**
 * Wire the page elements of web/index.html. Kept as the T-015 entry point
 * (web/server.test.mjs drives it against a DOM double that carries only the
 * original four elements); the full T-022 wiring lives in bindLookupPage.
 */
export function startFromDocument(doc, { lookupImpl } = {}) {
  bindLookupPage(doc, { lookupImpl });
}

// Import-safe in Node: only wire the page when a document with the page's
// elements exists. Browser startup binds the live document once, here.
if (globalThis.document != null && typeof globalThis.document.getElementById === "function") {
  bindLookupPage(globalThis.document);
}