// PhraseMatch browser lookup client (T-021).
//
// Delivers semantic lookup events to the browser as the backend sends them
// (docs/plan/poc-plan.md §4 SSE, §6 latency and failure handling).
//
//   lookup(phrase, {signal, onEvent, fetchImpl})
//
// POSTs the fixed Russian → German/English request to the relative
// /api/v1/lookups route with browser fetch (or an injected fetchImpl) and
// consumes the text/event-stream response:
//
// - onEvent(name, data) is called synchronously for every named frame as it
//   arrives, while the response is still open, with data parsed as JSON.
//   Unknown event names are delivered too, unvalidated (forward
//   compatibility). A frame is delivered only once its terminating blank
//   line has arrived; event data must be one JSON object, and a frame whose
//   data field is missing or empty rejects instead of vanishing (review
//   rounds 4–5), so an omitted `data:` on a terminal event cannot let a
//   later terminal resolve the lookup. Every contract event envelope is
//   validated against the schemas the contract tests compile before onEvent
//   sees it (review rounds 2–5), via validateEvent() of
//   web/contract-validate.mjs: `accepted` carries {requestId} as a UUID,
//   `preview` carries {meaning, language, variant} with the §3 field types,
//   `complete` is the closed shape {card, servedFrom} — the card passes
//   card.schema.json (UUID id, positive revision, RFC 3339 UTC updatedAt
//   with real calendar validity, seed or fully-specified generated
//   provenance, closed CardContent) and servedFrom is stored or generated,
//   with no extra field at the envelope level — and `lookup_error` is the
//   closed shape {code, message, retryable} with one of the contract's
//   stream-error codes (HTTP-only codes such as invalid_request are
//   rejected), a 1–500-character message and a boolean retryable (poc-plan
//   §4). Otherwise a ProtocolLookupError rejects.
// - The first terminal event ends the lookup: `complete` resolves the
//   returned promise with the event payload ({card, servedFrom});
//   `lookup_error` rejects with a typed StreamLookupError. Frames after the
//   first terminal event are not delivered. A terminal frame truncated at
//   EOF (no blank line) is not a terminal event: the lookup is interrupted.
// - Failures reject with distinct LookupError subtypes (see `type` below),
//   so callers can tell a typed HTTP error, a terminal stream error, EOF
//   before terminal, abort and timeout apart. Every exit path releases the
//   body reader and its lock and clears the deadline timer — including an
//   HTTP error body, which is read through the same registered reader so a
//   stalled or late 503 body is cancelled and released like any other (a
//   response that arrives after the lookup already settled is cancelled
//   too); each lookup performs at most one POST (no replay, no reconnect,
//   and fetch redirects are not followed, so a 307/308 cannot issue a
//   second POST).
// - The twelve-second request deadline (poc-plan §6) is enforced with a
//   timer across the whole exchange including body reads. The timer stays
//   ref'd so the deadline fires even when the event loop has nothing else
//   pending (an isolated stalled-body lookup must not exit early).
//
// This module is transport only: proxying, UI state and card rendering live
// elsewhere (T-015, T-020, T-022).

import { validateEvent } from "./contract-validate.mjs";
import { SseParser } from "./sse.mjs";

/** Relative lookup route (poc-plan §4); the browser resolves it against the page. */
export const LOOKUP_PATH = "/api/v1/lookups";

/** Client request deadline in milliseconds (poc-plan §6: "Give the client twelve seconds"). */
export const REQUEST_DEADLINE_MS = 12_000;

/** Fixed request body shape: ru source, de then en targets, in that order. */
function lookupRequest(phrase) {
  return JSON.stringify({
    phrase,
    sourceLanguage: "ru",
    targetLanguages: ["de", "en"],
  });
}

/**
 * Base class of every failure this client reports. Discriminate with
 * `instanceof` or with the stable `type` string:
 *
 * - "http"         HttpLookupError        — response was not ok; carries the
 *                                           {code, message, retryable} JSON
 *                                           envelope fields when present.
 * - "transport"    TransportLookupError   — fetch or a body read threw.
 * - "stream_error" StreamLookupError      — terminal `lookup_error` event;
 *                                           carries code, message, retryable.
 * - "eof"          InterruptedLookupError — the stream ended before any
 *                                           terminal event (interrupted lookup).
 * - "abort"        AbortLookupError       — the caller's signal aborted.
 * - "timeout"      TimeoutLookupError     — the request deadline elapsed.
 * - "protocol"     ProtocolLookupError    — a frame's data was missing, not
 *                                           one JSON object, or violated
 *                                           its contract event schema
 *                                           (validateEvent), or onEvent
 *                                           threw.
 */
export class LookupError extends Error {
  constructor(type, message, options) {
    super(message, options);
    this.name = new.target.name;
    this.type = type;
  }
}

export class HttpLookupError extends LookupError {
  constructor({ status, code, message, retryable, cause }) {
    super(
      "http",
      typeof message === "string" && message !== ""
        ? message
        : `Lookup request failed with HTTP ${status}.`,
      cause === undefined ? undefined : { cause }
    );
    this.status = status;
    this.code = typeof code === "string" ? code : null;
    this.retryable = typeof retryable === "boolean" ? retryable : null;
  }
}

export class TransportLookupError extends LookupError {
  constructor(message, options) {
    super("transport", message, options);
  }
}

export class StreamLookupError extends LookupError {
  constructor({ code, message, retryable }) {
    super("stream_error", typeof message === "string" ? message : "Lookup failed.", undefined);
    this.code = typeof code === "string" ? code : null;
    this.retryable = typeof retryable === "boolean" ? retryable : null;
  }
}

export class InterruptedLookupError extends LookupError {
  constructor(message = "The lookup stream ended before a terminal event.", options) {
    super("eof", message, options);
  }
}

export class AbortLookupError extends LookupError {
  constructor(message = "The lookup was cancelled.", options) {
    super("abort", message, options);
  }
}

export class TimeoutLookupError extends LookupError {
  constructor(message = "The lookup request deadline elapsed.", options) {
    super("timeout", message, options);
  }
}

export class ProtocolLookupError extends LookupError {
  constructor(message, options) {
    super("protocol", message, options);
  }
}

const TERMINAL_EVENTS = new Set(["complete", "lookup_error"]);

function isJsonObject(value) {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/**
 * Cancel a response body whose lookup already settled (review round 2), so
 * a late 200/503 body is not left open. A response with no cancellable body
 * is already gone; cancel() failures on an already-closed stream are noise.
 */
function cancelResponseBody(response) {
  try {
    const body = response?.body;
    if (body != null && typeof body.cancel === "function") {
      Promise.resolve(body.cancel()).catch(() => {});
    }
  } catch {
    // Nothing cancellable left on this response.
  }
}

/**
 * Run one lookup and resolve with the `complete` event payload
 * ({card, servedFrom}); reject with a LookupError subtype on any failure.
 *
 * @param {string} phrase Russian source phrase (1–160 characters per contract).
 * @param {object} [options]
 * @param {AbortSignal} [options.signal] Cancels the request; aborted work
 *   stops delivering events and releases the body reader.
 * @param {(name: string, data: any) => void} [options.onEvent] Receives every
 *   named event synchronously as it arrives, including unknown names.
 * @param {typeof fetch} [options.fetchImpl=globalThis.fetch] Injected fetch
 *   (tests, proxy). Exactly one POST is performed per lookup.
 * @param {number} [options.deadlineMs=REQUEST_DEADLINE_MS] Request deadline;
 *   the default is the contract's twelve seconds.
 * @returns {Promise<{card: object, servedFrom: "stored" | "generated"}>}
 */
export function lookup(phrase, options = {}) {
  const { signal, onEvent, fetchImpl = globalThis.fetch, deadlineMs = REQUEST_DEADLINE_MS } =
    options;

  if (typeof phrase !== "string" || phrase.trim() === "") {
    return Promise.reject(new TypeError("phrase must be a non-empty string"));
  }
  if (typeof fetchImpl !== "function") {
    return Promise.reject(new TypeError("fetchImpl must be a function"));
  }

  // Already-cancelled work performs no POST at all ("at most one POST").
  if (signal?.aborted === true) {
    return Promise.reject(new AbortLookupError(undefined, { cause: signal.reason }));
  }

  const controller = new AbortController();
  let reader = null;
  let finished = false;
  let settle = null;
  const done = new Promise((resolve, reject) => {
    settle = { resolve, reject };
  });
  // Prevent an unused floating rejection if the caller never attaches a
  // handler before the promise settles (the caller still sees the rejection).
  done.catch(() => {});

  const parser = new SseParser((frame) => handleFrame(frame));

  // Single exit path: stop the clock, detach the signal, abort the fetch,
  // release the body reader on every exit, and settle exactly once.
  function finish(error, value) {
    if (finished) return false;
    finished = true;
    clearTimeout(deadlineTimer);
    signal?.removeEventListener("abort", onExternalAbort);
    const pendingReader = reader;
    reader = null;
    if (pendingReader) {
      // cancel() closes the stream but leaves stream.locked true; release the
      // lock too so every exit frees the reader completely (review round 1).
      pendingReader.cancel().catch(() => {});
      try {
        pendingReader.releaseLock();
      } catch {
        // The lock was already released; nothing left to free.
      }
    }
    controller.abort();
    if (error) settle.reject(error);
    else settle.resolve(value);
    return true;
  }

  // The timer stays ref'd (no unref): a stalled-body lookup with an otherwise
  // idle event loop must still reach its deadline instead of exiting early
  // (review round 1). finish() clears it on every exit, so nothing lingers.
  const deadlineTimer = setTimeout(() => {
    finish(new TimeoutLookupError());
  }, deadlineMs);

  function onExternalAbort() {
    finish(new AbortLookupError(undefined, { cause: signal.reason }));
  }
  signal?.addEventListener("abort", onExternalAbort, { once: true });

  function handleFrame({ event, data }) {
    // Aborted, timed-out or already-terminalled lookups stop delivering.
    if (finished) return;
    // A frame closed by a blank line whose data field is missing or empty
    // (review rounds 4–5) carries no payload: reject it here instead of
    // letting the frame disappear, so an omitted `data:` on a terminal
    // event cannot let a later terminal resolve the lookup.
    if (data === "") {
      finish(new ProtocolLookupError(`The "${event}" event frame carried no data.`));
      return;
    }
    let payload;
    try {
      payload = JSON.parse(data);
    } catch (cause) {
      finish(new ProtocolLookupError("A lookup event carried malformed JSON data.", { cause }));
      return;
    }
    // Validate the payload before onEvent sees it and before a terminal event
    // can resolve or reject (review rounds 1–5): every frame carries one
    // JSON object, and every contract event envelope (accepted, preview,
    // complete, lookup_error) is validated against the schemas the contract
    // tests compile — the closed complete shape rejects extra fields, and
    // the closed lookup_error shape rejects an empty message and the
    // HTTP-only codes such as invalid_request. Unknown event names have no
    // schema and pass through unvalidated (forward compatibility).
    if (!isJsonObject(payload)) {
      finish(new ProtocolLookupError("A lookup event carried JSON data that was not one object."));
      return;
    }
    if (!validateEvent(event, payload)) {
      finish(
        new ProtocolLookupError(
          `The "${event}" event carried a payload that violates the contract.`
        )
      );
      return;
    }
    if (typeof onEvent === "function") {
      try {
        onEvent(event, payload);
      } catch (cause) {
        finish(
          cause instanceof LookupError
            ? cause
            : new ProtocolLookupError("The onEvent handler failed.", { cause })
        );
        return;
      }
    }
    if (!TERMINAL_EVENTS.has(event)) return;
    if (event === "complete") {
      finish(null, payload);
    } else {
      finish(
        new StreamLookupError({ code: payload?.code, message: payload?.message, retryable: payload?.retryable })
      );
    }
  }

  (async () => {
    let response;
    try {
      response = await fetchImpl(LOOKUP_PATH, {
        method: "POST",
        headers: { "Content-Type": "application/json", Accept: "text/event-stream" },
        body: lookupRequest(phrase),
        // Single-POST policy: never follow a 307/308 into a second POST
        // (review round 1). A redirect response is a typed HTTP error.
        redirect: "manual",
        signal: controller.signal,
      });
    } catch (cause) {
      // An abort/timeout that landed while the POST was in flight already
      // settled; its fetch rejection is expected noise.
      finish(
        new TransportLookupError("The lookup request could not be sent.", { cause })
      );
      return;
    }
    if (finished) {
      // The lookup already settled (abort/timeout) while the POST was in
      // flight: cancel the late response body so it is not left open
      // (review round 2), then drop the response on the floor.
      cancelResponseBody(response);
      return;
    }

    if (!response.ok) {
      // Pre-stream errors use the {code, message, retryable} JSON envelope
      // (poc-plan §4). The error body is read incrementally through the
      // registered reader, so the shared cleanup in finish() cancels and
      // releases it on every exit — a stalled 503 body cannot hold the lock
      // or the stream open past the deadline (review round 2). An
      // unparseable or failed error body still yields a typed HTTP error.
      let text = "";
      const errorBody = response.body;
      if (errorBody != null && typeof errorBody.getReader === "function") {
        reader = errorBody.getReader();
        const errorDecoder = new TextDecoder();
        for (;;) {
          if (finished) break;
          let read;
          try {
            read = await reader.read();
          } catch {
            break; // a failing error body still yields a typed HTTP error
          }
          if (read.done) break;
          text += errorDecoder.decode(read.value, { stream: true });
        }
        text += errorDecoder.decode();
      }
      let envelope;
      try {
        envelope = JSON.parse(text);
      } catch {
        envelope = undefined;
      }
      // finish() cancels and releases the reader registered above on this
      // exit, so the lock is freed even after a clean end-of-body.
      finish(
        new HttpLookupError({
          status: response.status,
          code: envelope?.code,
          message: envelope?.message,
          retryable: envelope?.retryable,
        })
      );
      return;
    }

    const body = response.body;
    if (body == null || typeof body.getReader !== "function") {
      // A 200 without a body is an immediate EOF: interrupted before terminal.
      finish(new InterruptedLookupError());
      return;
    }
    reader = body.getReader();

    for (;;) {
      if (finished) break;
      let read;
      try {
        read = await reader.read();
      } catch (cause) {
        finish(new TransportLookupError("The lookup stream failed.", { cause }));
        break;
      }
      if (read.done) {
        // Let the parser flush its decoder tail and process a final
        // unterminated line. A frame whose blank line never arrived is
        // dropped, so a terminal event truncated at EOF leaves the lookup
        // interrupted rather than resolving.
        try {
          parser.end();
        } catch (cause) {
          finish(
            cause instanceof LookupError
              ? cause
              : new TransportLookupError("The lookup stream ended unexpectedly.", { cause })
          );
          break;
        }
        if (!finished) finish(new InterruptedLookupError());
        break;
      }
      try {
        parser.push(read.value);
      } catch (cause) {
        finish(
          cause instanceof LookupError
            ? cause
            : new ProtocolLookupError("A lookup event could not be decoded.", { cause })
        );
        break;
      }
      // A terminal event, abort or timeout inside handleFrame ends the loop.
    }
    // The async wrapper must NOT return `done`: an async function adopts a
    // returned promise, so a rejection would surface twice and the wrapper's
    // own promise would float unhandled.
  })().catch((cause) => {
    // An unexpected throw still settles the lookup instead of hanging it;
    // finish() ignores the error if another path already settled.
    finish(new TransportLookupError("The lookup request failed unexpectedly.", { cause }));
  });

  return done;
}