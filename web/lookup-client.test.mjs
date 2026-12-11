// Tests for web/lookup-client.mjs (T-021). Runs offline on Node 24:
//   node --test web/lookup-client.test.mjs
//
// The shared wire fixtures from contract/fixtures drive the client through a
// controlled ReadableStream and an injected fetchImpl. The tests cover the
// acceptance criteria: useful preview delivered while the fake response is
// still open (split Cyrillic bytes and split CRLF boundaries), stored hits
// skipping preview, and distinct typed handling for HTTP errors, terminal
// stream errors, EOF before terminal, abort and timeout — with at most one
// POST per lookup and the reader released on every exit.

import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import {
  lookup,
  LookupError,
  HttpLookupError,
  TransportLookupError,
  StreamLookupError,
  InterruptedLookupError,
  AbortLookupError,
  TimeoutLookupError,
  ProtocolLookupError,
  LOOKUP_PATH,
  REQUEST_DEADLINE_MS,
} from "./lookup-client.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const fixturesDir = path.resolve(here, "..", "contract", "fixtures");
const encoder = new TextEncoder();
const decoder = new TextDecoder();

const PHRASE = "делать из мухи слона";

const readBytes = (rel) => new Uint8Array(readFileSync(path.join(fixturesDir, rel)));
const readJson = (rel) => JSON.parse(readFileSync(path.join(fixturesDir, rel), "utf8"));
const utf8 = (s) => new Uint8Array(encoder.encode(s));

function toCrlf(bytes) {
  return encoder.encode(decoder.decode(bytes).replaceAll("\n", "\r\n"));
}

function indexOfSequence(haystack, needle, from = 0) {
  for (let i = from; i <= haystack.length - needle.length; i += 1) {
    let hit = true;
    for (let j = 0; j < needle.length; j += 1) {
      if (haystack[i + j] !== needle[j]) {
        hit = false;
        break;
      }
    }
    if (hit) return i;
  }
  return -1;
}

// --- Controlled stream and fetch stub -------------------------------------------

// A ReadableStream the test feeds by hand, so frames can be delivered while
// the response is still open and cancellation can be observed. The cancel
// counter only increments when the client cancels an open stream (after a
// clean close() the source cancel is not invoked).
function controlledStream() {
  const state = { controller: null, cancelCount: 0, done: false };
  const stream = new ReadableStream({
    start(c) {
      state.controller = c;
    },
    cancel() {
      state.cancelCount += 1;
      state.done = true;
    },
  });
  return {
    stream,
    push(bytes) {
      if (state.done) return; // the reader was cancelled or the stream closed
      try {
        state.controller.enqueue(bytes);
      } catch {
        state.done = true;
      }
    },
    close() {
      if (state.done) return;
      state.done = true;
      state.controller.close();
    },
    error(err) {
      if (state.done) return;
      state.done = true;
      state.controller.error(err);
    },
    get cancelCount() {
      return state.cancelCount;
    },
    // Review round 1: the client must release the reader *lock* on every
    // exit, not just cancel the stream. cancel() leaves stream.locked true.
    get locked() {
      return stream.locked;
    },
  };
}

function fetchStub(makeResponse) {
  const calls = [];
  const fetchImpl = async (url, init) => {
    calls.push({ url, init });
    return makeResponse(url, init);
  };
  return { fetchImpl, calls };
}

const sseResponse = (stream) =>
  new Response(stream, { status: 200, headers: { "content-type": "text/event-stream" } });

const yieldToEventLoop = () => new Promise((resolve) => setImmediate(resolve));

// Let the client reach its pending body read after the test pushed bytes.
const settleRead = async () => {
  await yieldToEventLoop();
  await yieldToEventLoop();
};

function recordedEvents() {
  const events = [];
  return {
    events,
    onEvent: (name, data) => events.push([name, data]),
  };
}

function assertTyped(error, type, ExtraCheck) {
  assert.ok(error instanceof LookupError, "every failure is a LookupError");
  assert.equal(error.type, type, `failure type is ${type}`);
  if (ExtraCheck) ExtraCheck(error);
}

// --- Request shape and the happy generated path ------------------------------------

describe("lookup request and generated.sse", () => {
  it("sends exactly one fixed POST to /api/v1/lookups and resolves with the complete payload", async () => {
    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    const bytes = readBytes("wire/generated.sse");
    push(bytes);
    close();
    const result = await done;

    assert.equal(calls.length, 1, "at most one POST per lookup");
    assert.equal(calls[0].url, LOOKUP_PATH);
    assert.equal(calls[0].url, "/api/v1/lookups", "the route is relative");
    assert.equal(calls[0].init.method, "POST");
    assert.equal(calls[0].init.headers["Content-Type"], "application/json");
    assert.equal(calls[0].init.headers.Accept, "text/event-stream");
    assert.equal(
      calls[0].init.redirect,
      "manual",
      "redirect following is disabled so a 307/308 cannot issue a second POST"
    );
    assert.deepEqual(JSON.parse(calls[0].init.body), {
      phrase: PHRASE,
      sourceLanguage: "ru",
      targetLanguages: ["de", "en"],
    });
    assert.deepEqual(JSON.parse(calls[0].init.body), readJson("wire/lookup-request.json"));

    assert.deepEqual(events.map(([name]) => name), ["accepted", "preview", "complete"]);
    assert.equal(result.servedFrom, "generated");
    assert.deepEqual(result.card.content, readJson("fake/make-mountain.json"));
    assert.equal(events[1][1].variant.phrase, "aus einer Mücke einen Elefanten machen");
    assert.equal(ctl.locked, false, "the reader lock is released on completion");
  });

  it("delivers the preview while the response is still open, across split UTF-8 and split CRLF", async () => {
    const crlf = toCrlf(readBytes("wire/generated.sse"));

    // Split inside the blank line that ends the preview frame, between its
    // CR and LF: the frame may only dispatch when the next chunk starts.
    const firstBreak = indexOfSequence(crlf, [0x0d, 0x0a, 0x0d, 0x0a]);
    const secondBreak = indexOfSequence(crlf, [0x0d, 0x0a, 0x0d, 0x0a], firstBreak + 1);
    assert.ok(secondBreak > 0, "the fixture has a second frame terminator");
    const splitCrlf = secondBreak + 3; // chunk ends with ...\r\n\r

    // Split between the two bytes of the Cyrillic "д" in the complete card.
    const splitUtf8 = indexOfSequence(crlf, utf8("д"));
    assert.ok(splitUtf8 > splitCrlf, "the Cyrillic split sits inside the last frame");

    const { stream, push, close } = controlledStream();
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });

    push(crlf.slice(0, splitCrlf));
    push(crlf.slice(splitCrlf, splitUtf8 + 1));
    await settleRead();

    // accepted and preview arrived; the response is still open (never closed).
    assert.deepEqual(events.map(([name]) => name), ["accepted", "preview"]);
    assert.ok(!events[1][1].variant.phrase.includes("�"), "preview text is intact");

    push(crlf.slice(splitUtf8 + 1));
    close();
    const result = await done;

    assert.deepEqual(events.map(([name]) => name), ["accepted", "preview", "complete"]);
    assert.equal(result.servedFrom, "generated");
    assert.equal(
      result.card.content.source.phrase,
      PHRASE,
      "the Cyrillic phrase reassembled exactly across the split"
    );
    assert.deepEqual(result.card.content, readJson("fake/make-mountain.json"));
    assert.equal(calls.length, 1, "still exactly one POST");
  });

  it("resolves a stored hit from accepted straight to complete with no preview", async () => {
    const { stream, push, close } = controlledStream();
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(readBytes("wire/stored.sse"));
    close();
    const result = await done;

    assert.deepEqual(events.map(([name]) => name), ["accepted", "complete"], "stored hits skip preview");
    assert.equal(result.servedFrom, "stored");
    assert.deepEqual(result.card.content, readJson("fake/make-mountain.json"));
    assert.equal(calls.length, 1);
  });
});

// --- Typed failure handling ----------------------------------------------------------

describe("lookup failure typing", () => {
  it("rejects a typed HTTP error from the JSON envelope", async () => {
    const envelope = readJson("wire/error.json");
    const { fetchImpl, calls } = fetchStub(
      () => new Response(JSON.stringify(envelope), { status: 400 })
    );

    await assert.rejects(
      lookup(PHRASE, { fetchImpl }),
      (error) => {
        assertTyped(error, "http", (e) => {
          assert.ok(e instanceof HttpLookupError);
          assert.equal(e.status, 400);
          assert.equal(e.code, "invalid_request");
          assert.equal(e.retryable, false);
          assert.equal(e.message, envelope.message);
        });
        return true;
      }
    );
    assert.equal(calls.length, 1, "the failed request is still one POST");
  });

  it("rejects a typed HTTP error even without a parseable envelope body", async () => {
    const { fetchImpl } = fetchStub(() => new Response("upstream exploded", { status: 503 }));
    await assert.rejects(lookup(PHRASE, { fetchImpl }), (error) => {
      assertTyped(error, "http", (e) => {
        assert.equal(e.status, 503);
        assert.equal(e.code, null);
        assert.equal(e.retryable, null);
      });
      return true;
    });
  });

  it("treats a 307/308 redirect as a typed HTTP error without a second POST", async () => {
    // Review round 1: with redirect: "manual" a 307/308 is returned to the
    // client instead of being followed into another POST.
    const { fetchImpl, calls } = fetchStub(
      () => new Response("", { status: 308, headers: { Location: "/api/v1/lookups" } })
    );
    await assert.rejects(lookup(PHRASE, { fetchImpl }), (error) => {
      assertTyped(error, "http", (e) => {
        assert.ok(e instanceof HttpLookupError);
        assert.equal(e.status, 308);
      });
      return true;
    });
    assert.equal(calls.length, 1, "the redirect does not issue a second POST");
    assert.equal(calls[0].init.redirect, "manual");
  });

  it("delivers lookup_error as a typed terminal event and rejects", async () => {
    const { stream, push, close } = controlledStream();
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(readBytes("wire/error.sse"));
    close();

    await assert.rejects(done, (error) => {
      assertTyped(error, "stream_error", (e) => {
        assert.ok(e instanceof StreamLookupError);
        assert.equal(e.code, "unsupported_phrase");
        assert.equal(e.retryable, false);
        assert.match(e.message, /not in the seed data/);
      });
      return true;
    });

    assert.deepEqual(events.map(([name]) => name), ["accepted", "lookup_error"]);
    assert.equal(events[1][1].code, "unsupported_phrase", "the terminal event was delivered typed");
    assert.equal(calls.length, 1);
  });

  it("rejects an interrupted lookup when the stream ends before a terminal event", async () => {
    const lf = readBytes("wire/generated.sse");
    // Keep only accepted + preview (up to the second blank line), then EOF.
    const firstBreak = indexOfSequence(lf, utf8("\n\n"));
    const secondBreak = indexOfSequence(lf, utf8("\n\n"), firstBreak + 1);
    const truncated = lf.slice(0, secondBreak + 2);

    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(truncated);
    close();

    await assert.rejects(done, (error) => {
      assertTyped(error, "eof", (e) => assert.ok(e instanceof InterruptedLookupError));
      return true;
    });
    assert.deepEqual(events.map(([name]) => name), ["accepted", "preview"]);
    assert.equal(calls.length, 1);
    assert.equal(ctl.locked, false, "the reader lock is released on EOF");
    // The stream was cleanly closed, so the client's reader.cancel() on exit
    // is a no-op at the source; release is observable on abort and timeout
    // below, where the stream is still open at the moment of cancellation.
  });

  it("rejects a complete frame truncated at EOF as an interrupted lookup", async () => {
    // Regression (review round 1): stored.sse minus its final newline. The
    // complete data line ends, but its blank line never arrives, so the
    // frame is not dispatched and the lookup must not resolve.
    const stored = readBytes("wire/stored.sse");
    const trimmed = stored.slice(0, stored.length - 1);

    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(trimmed);
    close();

    await assert.rejects(done, (error) => {
      assertTyped(error, "eof", (e) => assert.ok(e instanceof InterruptedLookupError));
      return true;
    });
    assert.deepEqual(events.map(([name]) => name), ["accepted"], "no terminal callback is delivered");
    assert.equal(calls.length, 1);
    assert.equal(ctl.locked, false);
  });

  it("rejects a lookup_error frame truncated at EOF as an interrupted lookup", async () => {
    // The same truncation on error.sse: EOF during an unterminated
    // lookup_error is an interrupted lookup, not a typed stream error.
    const err = readBytes("wire/error.sse");
    const trimmed = err.slice(0, err.length - 1);

    const { stream, push, close } = controlledStream();
    const { fetchImpl } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(trimmed);
    close();

    await assert.rejects(done, (error) => {
      assertTyped(error, "eof", (e) => assert.ok(e instanceof InterruptedLookupError));
      return true;
    });
    assert.deepEqual(events.map(([name]) => name), ["accepted"], "no terminal callback is delivered");
  });

  it("rejects an empty 200 body as an interrupted lookup", async () => {
    const { fetchImpl } = fetchStub(() => new Response(null, { status: 200 }));
    await assert.rejects(lookup(PHRASE, { fetchImpl }), (error) => {
      assertTyped(error, "eof", (e) => assert.ok(e instanceof InterruptedLookupError));
      return true;
    });
  });

  it("rejects a transport error when fetch itself fails", async () => {
    const cause = new TypeError("network down");
    const { fetchImpl, calls } = fetchStub(() => {
      throw cause;
    });
    await assert.rejects(lookup(PHRASE, { fetchImpl }), (error) => {
      assertTyped(error, "transport", (e) => {
        assert.ok(e instanceof TransportLookupError);
        assert.equal(e.cause, cause);
      });
      return true;
    });
    assert.equal(calls.length, 1);
  });

  it("rejects a stream that errors mid-read as a transport error", async () => {
    const ctl = controlledStream();
    const { stream, push, error: failStream } = ctl;
    const { fetchImpl } = fetchStub(() => sseResponse(stream));
    const done = lookup(PHRASE, { fetchImpl });
    push(utf8("event: accepted\ndata: {\"requestId\":\"r\"}\n\n"));
    await settleRead();
    failStream(new TypeError("connection reset"));
    await assert.rejects(done, (error) => {
      assertTyped(error, "transport", (e) => assert.ok(e instanceof TransportLookupError));
      return true;
    });
    assert.equal(ctl.locked, false, "the reader lock is released on stream error");
    await yieldToEventLoop();
  });

  it("rejects malformed JSON frame data as a protocol error", async () => {
    const { stream, push, close } = controlledStream();
    const { fetchImpl } = fetchStub(() => sseResponse(stream));
    const done = lookup(PHRASE, { fetchImpl });
    push(utf8("event: preview\ndata: {not json}\n\n"));
    close();
    await assert.rejects(done, (error) => {
      assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
      return true;
    });
  });
});

// --- Payload validation (review round 1) ----------------------------------------------

describe("lookup payload validation", () => {
  const frame = (name, data) => `event: ${name}\ndata: ${data}\n\n`;

  async function runWith(framesText) {
    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();
    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(utf8(framesText));
    close();
    return { done, events, calls };
  }

  it("rejects event data that is valid JSON but not one object", async () => {
    for (const data of ["null", "42", '"just a string"', "[1,2]", "true"]) {
      const { done, events, calls } = await runWith(
        frame("accepted", '{"requestId":"r"}') + frame("preview", data)
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `onEvent never sees the non-object frame (data: ${data})`
      );
      assert.equal(calls.length, 1);
    }
  });

  it("rejects event: complete with data: null instead of resolving", async () => {
    const { done, events, calls } = await runWith(
      frame("accepted", '{"requestId":"r"}') + frame("complete", "null")
    );
    await assert.rejects(done, (error) => {
      assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
      return true;
    });
    assert.deepEqual(events.map(([name]) => name), ["accepted"], "complete with null data is not delivered");
    assert.equal(calls.length, 1);
  });

  it("rejects a complete payload without a card or with an invalid servedFrom", async () => {
    const badPayloads = [
      '{"servedFrom":"stored"}', // no card
      '{"card":{"id":"c"}}', // no servedFrom
      '{"card":{"id":"c"},"servedFrom":null}',
      '{"card":{"id":"c"},"servedFrom":"cached"}', // servedFrom outside the contract
      '{"card":null,"servedFrom":"generated"}',
      '{"card":[1,2],"servedFrom":"stored"}', // card is not a JSON object
    ];
    for (const payload of badPayloads) {
      const { done, events } = await runWith(
        frame("accepted", '{"requestId":"r"}') + frame("complete", payload)
      );
      await assert.rejects(done, (error) => {
        assertTyped(error, "protocol", (e) => assert.ok(e instanceof ProtocolLookupError));
        return true;
      });
      assert.deepEqual(
        events.map(([name]) => name),
        ["accepted"],
        `malformed complete is not delivered (${payload})`
      );
    }
  });

  it("accepts a well-formed complete payload", async () => {
    const { done, events } = await runWith(
      frame("accepted", '{"requestId":"r"}') +
        frame("complete", '{"card":{"id":"c"},"servedFrom":"generated"}')
    );
    assert.deepEqual(await done, { card: { id: "c" }, servedFrom: "generated" });
    assert.deepEqual(events.map(([name]) => name), ["accepted", "complete"]);
  });
});

// --- Cancellation and timeout ---------------------------------------------------------

describe("lookup cancellation and timeout", () => {
  it("stops delivering events on abort and releases the reader", async () => {
    const ac = new AbortController();
    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { signal: ac.signal, onEvent, fetchImpl });
    push(utf8("event: accepted\ndata: {\"requestId\":\"r\"}\n\n"));
    await settleRead();
    assert.deepEqual(events.map(([name]) => name), ["accepted"]);

    ac.abort();
    await assert.rejects(done, (error) => {
      assertTyped(error, "abort", (e) => assert.ok(e instanceof AbortLookupError));
      return true;
    });
    await settleRead();
    assert.ok(ctl.cancelCount >= 1, "the body reader is released on abort");
    assert.equal(ctl.locked, false, "the reader lock is released on abort");

    // Late frames must not repaint: delivery stopped at the abort.
    push(utf8("event: preview\ndata: {\"meaning\":\"late\"}\n\n"));
    push(readBytes("wire/generated.sse"));
    close();
    await settleRead();
    assert.deepEqual(events.map(([name]) => name), ["accepted"], "aborted work stops delivering events");
    assert.equal(calls.length, 1, "the aborted lookup sent exactly one POST");
  });

  it("performs no POST at all when the signal is already aborted", async () => {
    const ac = new AbortController();
    ac.abort();
    const { fetchImpl, calls } = fetchStub(() => new Response(null, { status: 200 }));
    await assert.rejects(lookup(PHRASE, { signal: ac.signal, fetchImpl }), (error) => {
      assertTyped(error, "abort");
      return true;
    });
    assert.equal(calls.length, 0, "an already-cancelled lookup sends nothing");
  });

  it("enforces the twelve-second deadline through an open body", async (t) => {
    assert.equal(REQUEST_DEADLINE_MS, 12_000, "the contract deadline is twelve seconds");
    t.mock.timers.enable({ apis: ["setTimeout"] });

    const ctl = controlledStream();
    const { stream, push, close } = ctl;
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    await settleRead();
    push(utf8("event: accepted\ndata: {\"requestId\":\"r\"}\n\n"));
    await settleRead();
    assert.deepEqual(events.map(([name]) => name), ["accepted"]);

    // One millisecond short of the deadline: the lookup is still open.
    t.mock.timers.tick(REQUEST_DEADLINE_MS - 1);
    await settleRead();
    let state = "pending";
    done.then(
      () => {
        state = "resolved";
      },
      () => {
        state = "rejected";
      }
    );
    await yieldToEventLoop();
    assert.equal(state, "pending", "the deadline has not elapsed");

    t.mock.timers.tick(1);
    await assert.rejects(done, (error) => {
      assertTyped(error, "timeout", (e) => assert.ok(e instanceof TimeoutLookupError));
      return true;
    });

    // The deadline fired mid-body-read; delivery stops and the reader is gone.
    push(utf8("event: preview\ndata: {\"meaning\":\"late\"}\n\n"));
    close();
    await settleRead();
    assert.deepEqual(events.map(([name]) => name), ["accepted"], "timed-out work stops delivering events");
    assert.equal(calls.length, 1, "the timed-out lookup sent exactly one POST");
    assert.ok(ctl.cancelCount >= 1, "the body reader is released on timeout");
    assert.equal(ctl.locked, false, "the reader lock is released on timeout");
  });

  it("a short deadlineMs override also rejects mid-read", async (t) => {
    // Review round 1: mock time keeps deadline coverage deterministic, and
    // the deadline timer is no longer unref'd, so an otherwise-idle loop
    // still reaches the timeout instead of exiting early.
    t.mock.timers.enable({ apis: ["setTimeout"] });
    const ctl = controlledStream();
    const { stream, push } = ctl;
    const { fetchImpl } = fetchStub(() => sseResponse(stream));
    const done = lookup(PHRASE, { fetchImpl, deadlineMs: 30 });
    await settleRead();
    push(utf8("event: accepted\ndata: {\"requestId\":\"r\"}\n\n"));
    await settleRead();
    t.mock.timers.tick(30);
    await assert.rejects(done, (error) => {
      assertTyped(error, "timeout", (e) => assert.ok(e instanceof TimeoutLookupError));
      return true;
    });
    assert.equal(ctl.locked, false, "the reader lock is released on timeout");
    await yieldToEventLoop();
  });
});

// --- Terminal-event discipline -----------------------------------------------------------

describe("lookup terminal events", () => {
  it("ends at the first terminal event and ignores later frames", async () => {
    const { stream, push, close } = controlledStream();
    const { fetchImpl, calls } = fetchStub(() => sseResponse(stream));
    const { events, onEvent } = recordedEvents();

    const frame = (name, data) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
    const firstComplete = frame("complete", { card: { id: "first" }, servedFrom: "stored" });
    const secondComplete = frame("complete", { card: { id: "second" }, servedFrom: "generated" });

    const done = lookup(PHRASE, { onEvent, fetchImpl });
    push(utf8(frame("accepted", { requestId: "r" }) + firstComplete + secondComplete));
    close();

    const result = await done;
    assert.deepEqual(result, { card: { id: "first" }, servedFrom: "stored" });
    assert.deepEqual(events.map(([name]) => name), ["accepted", "complete"]);
    assert.equal(calls.length, 1);
  });

  it("resolves without an onEvent handler", async () => {
    const { stream, push, close } = controlledStream();
    const { fetchImpl } = fetchStub(() => sseResponse(stream));
    const done = lookup(PHRASE, { fetchImpl });
    push(
      utf8(
        "event: accepted\ndata: {\"requestId\":\"r\"}\n\n" +
          "event: complete\ndata: {\"card\":{\"id\":\"c\"},\"servedFrom\":\"generated\"}\n\n"
      )
    );
    close();
    assert.deepEqual(await done, { card: { id: "c" }, servedFrom: "generated" });
  });
});

