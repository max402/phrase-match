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
//   Unknown event names are delivered too (forward compatibility). A frame
//   is delivered only once its terminating blank line has arrived; event
//   data must be one JSON object. Terminal payloads are validated against
//   the contract before onEvent sees them (review rounds 2 and 3):
//   `complete` must carry a card that passes validateCard() — the full
//   Card wire envelope of contract/card.schema.json (UUID id, positive
//   revision, RFC 3339 UTC updatedAt, seed or fully-specified generated
//   provenance) and of contract/card-content.schema.json (the source,
//   meaning, de/en targets with variants and warnings, usageNotes and
//   origin fields the renderer reads) — plus a valid servedFrom, and
//   `lookup_error` must carry {code, message, retryable} fields of the
//   contract's types (poc-plan §4). Otherwise a ProtocolLookupError rejects.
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
 * - "protocol"     ProtocolLookupError    — a frame's data was not one JSON
 *                                           object, a terminal payload was
 *                                           malformed (card envelope or
 *                                           lookup_error fields), or
 *                                           onEvent threw.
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

/** The only servedFrom values the contract allows on a complete event (poc-plan §4). */
const SERVED_FROM_VALUES = new Set(["stored", "generated"]);

/** Card id is a UUID string (contract/card.schema.json). */
const UUID_PATTERN =
  /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;

/**
 * updatedAt is an instant in UTC in RFC 3339 canonical form
 * (contract/card.schema.json $defs.utcDateTime): uppercase T, a literal Z,
 * optional fractional seconds of 1–9 digits, no numeric offset. Calendar
 * validity (a real month/day) is checked separately below, as the schema's
 * date-time format requires.
 */
const UTC_DATE_TIME_PATTERN =
  /^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](\.[0-9]{1,9})?Z$/;

function isJsonObject(value) {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** A contract string field: present, a string, within [1, maxLength]. */
function isText(value, maxLength) {
  return typeof value === "string" && value.length >= 1 && value.length <= maxLength;
}

/**
 * True only for a real calendar instant: the pattern admits shapes like
 * 2026-02-30, so the date is normalized through Date.UTC (which overflows
 * Feb 30 into Mar 2) and compared back. Hour/minute/second ranges are
 * already enforced by the pattern.
 */
function isValidUtcDateTime(value) {
  if (typeof value !== "string" || !UTC_DATE_TIME_PATTERN.test(value)) return false;
  const [year, month, day] = value.slice(0, 10).split("-").map(Number);
  const normalized = new Date(Date.UTC(year, month - 1, day));
  return (
    normalized.getUTCFullYear() === year &&
    normalized.getUTCMonth() === month - 1 &&
    normalized.getUTCDate() === day
  );
}

/**
 * Provenance is {origin:"seed"} or {origin:"generated", provider, model,
 * promptVersion} with the contract's length bounds (card.schema.json). A
 * generated card without its provider fields is malformed: the review round
 * 3 probe found the client accepting provenance without them. Unknown extra
 * properties are tolerated (forward compatibility), as for unknown events.
 */
function isValidProvenance(provenance) {
  if (!isJsonObject(provenance)) return false;
  if (provenance.origin === "seed") return true;
  if (provenance.origin !== "generated") return false;
  return (
    isText(provenance.provider, 120) &&
    isText(provenance.model, 120) &&
    isText(provenance.promptVersion, 60)
  );
}

/** One ranked variant of a target (card-content.schema.json $defs.variant). */
function isValidVariant(variant) {
  return (
    isJsonObject(variant) &&
    isText(variant.phrase, 160) &&
    isText(variant.register, 60) &&
    isText(variant.closenessNote, 400) &&
    isText(variant.example, 400)
  );
}

/** One warning of a target (card-content.schema.json $defs.target.warnings). */
function isValidWarning(warning) {
  return isJsonObject(warning) && isText(warning.phrase, 160) && isText(warning.note, 400);
}

/**
 * One target at its fixed contract position: the de target comes first, the
 * en target second, each with 1–3 ranked variants and at most 3 warnings
 * (card-content.schema.json; the renderer prints them in this order).
 */
function isValidTarget(target, language) {
  return (
    isJsonObject(target) &&
    target.language === language &&
    Array.isArray(target.variants) &&
    target.variants.length >= 1 &&
    target.variants.length <= 3 &&
    target.variants.every(isValidVariant) &&
    Array.isArray(target.warnings) &&
    target.warnings.length <= 3 &&
    target.warnings.every(isValidWarning)
  );
}

/**
 * The CardContent fields renderCard() (web/card.mjs, T-020) reads: the ru
 * source, the meaning, exactly two targets (de then en) with their variants
 * and warnings, the usage notes and the origin block — all per
 * contract/card-content.schema.json. An empty {} content renders blank, so
 * it is malformed here rather than at paint time (review round 3).
 */
function isValidCardContent(content) {
  return (
    isJsonObject(content) &&
    isJsonObject(content.source) &&
    isText(content.source.phrase, 160) &&
    content.source.language === "ru" &&
    isText(content.meaning, 400) &&
    Array.isArray(content.targets) &&
    content.targets.length === 2 &&
    isValidTarget(content.targets[0], "de") &&
    isValidTarget(content.targets[1], "en") &&
    Array.isArray(content.usageNotes) &&
    content.usageNotes.length <= 4 &&
    content.usageNotes.every((note) => isText(note, 400)) &&
    isJsonObject(content.origin) &&
    (content.origin.status === "imagery" || content.origin.status === "unknown") &&
    isText(content.origin.note, 400)
  );
}

/**
 * Full validation of the `complete` card envelope (review round 3): a Card
 * is {id, revision, updatedAt, provenance, content} per
 * contract/card.schema.json — UUID id, positive integer revision, a valid
 * RFC 3339 UTC updatedAt, seed or fully-specified generated provenance —
 * and its content satisfies the CardContent fields the renderer needs per
 * contract/card-content.schema.json. A terminal can never resolve or reach
 * onEvent with an empty or half-formed card.
 */
function validateCard(card) {
  return (
    isJsonObject(card) &&
    typeof card.id === "string" &&
    UUID_PATTERN.test(card.id) &&
    Number.isInteger(card.revision) &&
    card.revision >= 1 &&
    isValidUtcDateTime(card.updatedAt) &&
    isValidProvenance(card.provenance) &&
    isValidCardContent(card.content)
  );
}

/**
 * A `lookup_error` terminal must carry the contract's error code, message
 * and retryability flag (poc-plan §4), so callers always have a typed code
 * and a boolean retryable — an empty {} is malformed, not a silent success.
 */
function isLookupErrorPayload(payload) {
  return (
    typeof payload.code === "string" &&
    payload.code !== "" &&
    typeof payload.message === "string" &&
    typeof payload.retryable === "boolean"
  );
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
    let payload;
    try {
      payload = JSON.parse(data);
    } catch (cause) {
      finish(new ProtocolLookupError("A lookup event carried malformed JSON data.", { cause }));
      return;
    }
    // Validate the payload before onEvent sees it and before a terminal event
    // can resolve or reject (review rounds 1–3): every frame carries one
    // JSON object; `complete` carries a card that passes the full validateCard()
    // envelope and content checks plus a valid servedFrom; `lookup_error`
    // carries {code, message, retryable}.
    if (!isJsonObject(payload)) {
      finish(new ProtocolLookupError("A lookup event carried JSON data that was not one object."));
      return;
    }
    if (
      event === "complete" &&
      (!validateCard(payload.card) || !SERVED_FROM_VALUES.has(payload.servedFrom))
    ) {
      finish(new ProtocolLookupError("The complete event carried a malformed payload."));
      return;
    }
    if (event === "lookup_error" && !isLookupErrorPayload(payload)) {
      finish(new ProtocolLookupError("The lookup_error event carried a malformed payload."));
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