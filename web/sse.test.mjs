// Tests for web/sse.mjs (T-021). Runs offline on Node 24:
//   node --test web/sse.test.mjs
//
// The shared wire fixtures from contract/fixtures/wire drive the parser
// through controlled byte chunkings: one shot, byte by byte, split multi-byte
// UTF-8 and split CRLF boundaries. A simple line-based reference parse of
// each fixture provides the expected frames independently of the parser.

import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import { SseParser } from "./sse.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const fixturesDir = path.resolve(here, "..", "contract", "fixtures");
const encoder = new TextEncoder();
const decoder = new TextDecoder();

const readBytes = (rel) => new Uint8Array(readFileSync(path.join(fixturesDir, rel)));
const readText = (rel) => readFileSync(path.join(fixturesDir, rel), "utf8");

// --- Reference parse of the wire format ---------------------------------------

// Independent of SseParser: split on newlines, apply the poc-plan §4 frame
// rule (one "event:" line, one "data:" line, blank line; ":" lines are
// comments). Data stays a string here; callers parse it. A frame dispatches
// when it carries at least one data field, even an empty one (review round
// 4), or an event field even with an empty value and no data field at all. A
// blank line with neither pending dispatches nothing. Each dispatched frame
// carries the number of "event:" and "data:" lines it accumulated, counting
// duplicates and empty values, the same rule the fixture checker applies
// (contract/tests/contract.test.mjs, review round 8).
function referenceParse(text) {
  const frames = [];
  let event = "";
  let eventCount = 0;
  let dataLines = [];
  const dispatch = () => {
    const data = dataLines.join("\n");
    const hasData = dataLines.length > 0;
    const hasEvent = eventCount > 0;
    const dataCount = dataLines.length;
    dataLines = [];
    if (hasData || hasEvent) {
      frames.push({
        event: eventCount === 0 ? "message" : event,
        data,
        eventCount,
        dataCount,
      });
    }
    event = "";
    eventCount = 0;
  };
  for (const line of text.split(/\r\n|\n|\r/)) {
    if (line === "") dispatch();
    else if (!line.startsWith(":")) {
      const colon = line.indexOf(":");
      const field = colon === -1 ? line : line.slice(0, colon);
      let value = colon === -1 ? "" : line.slice(colon + 1);
      if (value.startsWith(" ")) value = value.slice(1);
      if (field === "event") {
        event = value;
        eventCount += 1;
      } else if (field === "data") dataLines.push(value);
    }
  }
  if (dataLines.length > 0) dispatch();
  return frames;
}

const referenceFrames = (rel) => referenceParse(readText(rel));

// --- Parser harness ------------------------------------------------------------

function makeParser() {
  const frames = [];
  const parser = new SseParser((frame) => frames.push(frame));
  return { parser, frames };
}

function feedBytes(parser, bytes) {
  parser.push(bytes);
  parser.end();
  return bytes;
}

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

const utf8 = (s) => new Uint8Array(encoder.encode(s));

// --- Shared fixtures ------------------------------------------------------------

describe("SseParser on the shared wire fixtures", () => {
  for (const rel of ["wire/generated.sse", "wire/stored.sse", "wire/error.sse"]) {
    it(`delivers ${rel} frames in order in one push`, () => {
      const { parser, frames } = makeParser();
      feedBytes(parser, readBytes(rel));

      const expected = referenceFrames(rel);
      assert.deepEqual(
        frames.map((f) => f.event),
        expected.map((f) => f.event),
        "event names and order match the fixture"
      );
      assert.deepEqual(
        frames.map((f) => JSON.parse(f.data)),
        expected.map((f) => JSON.parse(f.data)),
        "frame payloads match the fixture"
      );
    });

    it(`delivers the same frames from ${rel} one byte at a time`, () => {
      const { parser, frames } = makeParser();
      const bytes = readBytes(rel);
      for (const byte of bytes) parser.push(new Uint8Array([byte]));
      parser.end();

      assert.deepEqual(frames, referenceFrames(rel), "byte-by-byte feeding matches the reference parse");
    });

    it(`delivers the same frames from ${rel} as CRLF split at every CR`, () => {
      const { parser, frames } = makeParser();
      const crlf = toCrlf(readBytes(rel));
      // Chunk so that every CR byte ends a chunk: each CRLF terminator is
      // split across the chunk boundary.
      let start = 0;
      for (let i = 0; i < crlf.length; i += 1) {
        if (crlf[i] === 0x0d) {
          parser.push(crlf.slice(start, i + 1));
          start = i + 1;
        }
      }
      parser.push(crlf.slice(start));
      parser.end();

      const expected = referenceFrames(rel);
      assert.deepEqual(
        frames.map((f) => [f.event, JSON.parse(f.data)]),
        expected.map((f) => [f.event, JSON.parse(f.data)]),
        "split CRLF delivers exactly the fixture frames"
      );
      assert.equal(
        frames.length,
        expected.length,
        "no extra or duplicated frames from split terminators"
      );
    });
  }

  it("follows the fixture event orders: generated, stored and error", () => {
    const orders = {
      "wire/generated.sse": ["accepted", "preview", "complete"],
      "wire/stored.sse": ["accepted", "complete"],
      "wire/error.sse": ["accepted", "lookup_error"],
    };
    for (const rel of Object.keys(orders)) {
      const { parser, frames } = makeParser();
      feedBytes(parser, readBytes(rel));
      assert.deepEqual(frames.map((f) => f.event), orders[rel], `${rel} order`);
    }
  });

  it("reconstructs fixture content exactly (fake card and phrases)", () => {
    const fakeContent = JSON.parse(readText("fake/make-mountain.json"));
    const { parser, frames } = makeParser();
    feedBytes(parser, readBytes("wire/generated.sse"));

    const complete = JSON.parse(frames.find((f) => f.event === "complete").data);
    assert.deepEqual(complete.card.content, fakeContent, "complete card content equals the fake fixture");
    assert.equal(complete.servedFrom, "generated");

    const preview = JSON.parse(frames.find((f) => f.event === "preview").data);
    assert.equal(
      preview.variant.phrase,
      fakeContent.targets[0].variants[0].phrase,
      "preview mirrors the top German variant"
    );
    assert.ok(!preview.variant.phrase.includes("�"), "no replacement characters");

    const { parser: p2, frames: f2 } = makeParser();
    feedBytes(p2, readBytes("wire/stored.sse"));
    const stored = JSON.parse(f2.find((f) => f.event === "complete").data);
    assert.deepEqual(stored.card.content, fakeContent);
    assert.equal(stored.servedFrom, "stored");

    const { parser: p3, frames: f3 } = makeParser();
    feedBytes(p3, readBytes("wire/error.sse"));
    const lookupError = JSON.parse(f3.find((f) => f.event === "lookup_error").data);
    assert.equal(lookupError.code, "unsupported_phrase");
    assert.equal(lookupError.retryable, false);
  });
});

// --- Chunk-boundary behaviour ----------------------------------------------------

describe("SseParser chunk boundaries", () => {
  it("decodes a multi-byte character split between two chunks", () => {
    const phrase = "делать из мухи слона";
    const bytes = utf8(`event: preview\ndata: {"phrase":"${phrase}"}\n\n`);
    // "д" is two bytes (0xD0 0xB4); split between them.
    const d = indexOfSequence(bytes, utf8("д"));
    assert.ok(d > 0, "fixture contains a Cyrillic character to split");

    const { parser, frames } = makeParser();
    parser.push(bytes.slice(0, d + 1));
    assert.deepEqual(frames, [], "a half character delivers nothing");
    parser.push(bytes.slice(d + 1));
    parser.end();

    assert.equal(frames.length, 1);
    assert.deepEqual(JSON.parse(frames[0].data), { phrase });
    assert.ok(!frames[0].data.includes("�"), "the split character is not mangled");
  });

  it("treats a CRLF split across chunks as one line terminator", () => {
    // CR ends the first chunk, LF starts the second: exactly one line ends.
    const { parser, frames } = makeParser();
    parser.push(utf8("event: accepted\r"));
    parser.push(utf8("\ndata: {\"requestId\":\"r1\"}\r"));
    parser.push(utf8("\n\r"));
    parser.push(utf8("\nevent: complete\r\ndata: {\"card\":{}}\r\n\r\n"));
    parser.end();

    assert.deepEqual(
      frames.map((f) => [f.event, f.data]),
      [
        ["accepted", "{\"requestId\":\"r1\"}"],
        ["complete", "{\"card\":{}}"],
      ],
      "split CRLF produces no empty or duplicated frames"
    );
  });

  it("keeps a CR, an empty chunk and a following LF as one CRLF terminator", () => {
    // Regression (review round 1): a chunk ending in CR, empty chunk(s),
    // then LF. The empty chunks must not consume the pending CR, or the LF
    // would manufacture a blank line and dispatch the frame early — here
    // with the wrong name and split data.
    const { parser, frames } = makeParser();
    parser.push(utf8("event: a\ndata: 1\r"));
    parser.push(new Uint8Array(0)); // empty decoded chunk between CR and LF
    parser.push(""); // empty string chunk as well
    assert.deepEqual(frames, [], "nothing dispatched while the CRLF is incomplete");

    parser.push(utf8("\n")); // completes the CRLF; must NOT be a blank line
    assert.deepEqual(frames, [], "the CR + empty + LF sequence is one CRLF, not a blank line");

    parser.push(utf8("data: 2\r\n\r\n"));
    parser.end();
    assert.deepEqual(
      frames.map((f) => [f.event, f.data]),
      [["a", "1\n2"]],
      "the frame dispatches once, whole, at its real blank line"
    );
  });

  it("delivers each frame as soon as its blank line arrives, mid-stream", () => {
    // The whole point of incremental parsing: frames appear while the stream
    // is still open, not at end().
    const { parser, frames } = makeParser();
    parser.push(utf8("event: accepted\ndata: {\"requestId\":\"r\"}\n\n"));
    assert.deepEqual(frames.map((f) => f.event), ["accepted"]);
    parser.push(utf8("event: preview\ndata: {\"meaning\":\"m\"}\n\n"));
    assert.deepEqual(frames.map((f) => f.event), ["accepted", "preview"]);
    parser.push(utf8("event: complete\ndata: {\"card\":{},\"servedFrom\":\"generated\"}\n\n"));
    assert.deepEqual(frames.map((f) => f.event), ["accepted", "preview", "complete"]);
    // Nothing was closed; the parser is simply mid-stream.
  });
});

// --- Comments, unknown names and field rules --------------------------------------

describe("SseParser comments, unknown events and field rules", () => {
  it("ignores comments anywhere, including split across chunks", () => {
    const { parser, frames } = makeParser();
    parser.push(utf8(": keep"));
    parser.push(utf8("-alive\r\n\r\n"));
    parser.push(utf8(": between frames\nevent: accepted\n"));
    parser.push(utf8("data: {\"requestId\":\"r\"}\n\r\n: trailing comment\n"));
    parser.end();

    assert.deepEqual(frames, [
      { event: "accepted", data: "{\"requestId\":\"r\"}", eventCount: 1, dataCount: 1 },
    ]);
  });

  it("delivers a comment-only stream as no frames", () => {
    const { parser, frames } = makeParser();
    parser.push(utf8(": ping\n\n: ping\r\n\r\n"));
    parser.end();
    assert.deepEqual(frames, []);
  });

  it("passes unknown event names through unchanged", () => {
    const { parser, frames } = makeParser();
    parser.push(utf8("event: future_widget\ndata: {\"anything\":[1,2]}\n\n"));
    parser.end();
    assert.deepEqual(frames, [
      { event: "future_widget", data: "{\"anything\":[1,2]}", eventCount: 1, dataCount: 1 },
    ]);
  });

  it("joins multiple data lines, strips one leading space and defaults the name to message", () => {
    const { parser, frames } = makeParser();
    parser.push(utf8("data: first\ndata:  second\n\n"));
    parser.end();
    assert.deepEqual(frames, [
      { event: "message", data: "first\n second", eventCount: 0, dataCount: 2 },
    ]);
  });

  it("keeps duplicate field counts a later event name cannot hide", () => {
    // Review round 8: a second "event:" line overwrites the accumulated name
    // and extra "data:" lines join into one payload, so {event, data} alone
    // cannot show that the frame is not the contract's one-event one-data
    // shape — a terminal frame with two event names used to resolve the
    // lookup under whichever name won. The dispatched frame therefore carries
    // both counts, counting duplicates and an empty-valued event field, so
    // the client can enforce the fixture checker's frame rule.
    const { parser, frames } = makeParser();
    parser.push(utf8("event: lookup_error\nevent:\nevent: complete\ndata: one\ndata: two\n\n"));
    parser.end();
    assert.deepEqual(frames, [
      { event: "complete", data: "one\ntwo", eventCount: 3, dataCount: 2 },
    ]);
  });

  it("dispatches a frame whose last event line is explicitly empty", () => {
    // Review round 9: this frame counted two event lines, but the surviving
    // name was "", so the truthiness test treated it as a frame with no event
    // at all and dropped it — a blank-line-terminated lookup_error in the
    // middle of the stored fixture vanished and the later complete resolved
    // the lookup. Whether an event line was present is answered by the count,
    // so the frame dispatches, and its empty name is preserved rather than
    // defaulted so the client can reject it.
    const text = "event: lookup_error\nevent:\n\n";
    const { parser, frames } = makeParser();
    parser.push(utf8(text));
    parser.end();
    assert.deepEqual(frames, [
      { event: "", data: "", eventCount: 2, dataCount: 0 },
    ]);
    assert.deepEqual(referenceParse(text), frames);
  });

  it("keeps an explicitly empty event name instead of defaulting it to message", () => {
    // The "message" default belongs to a frame with no "event:" line (the one
    // case the SSE wire format defines it for). An "event:" line with an empty
    // value names no event, so "" must reach the client: renaming it to
    // "message" delivered the frame as an unknown event instead of rejecting
    // it (review round 9).
    const text = "event:\ndata: {}\n\n";
    const { parser, frames } = makeParser();
    parser.push(utf8(text));
    parser.end();
    assert.deepEqual(frames, [
      { event: "", data: "{}", eventCount: 1, dataCount: 1 },
    ]);
    assert.deepEqual(referenceParse(text), frames);
  });

  it("dispatches a blank-line-terminated frame that omits the data field", () => {
    // Review round 5: "event: complete\n\n" used to disappear entirely, and
    // a later complete frame silently resolved the lookup. A frame closed by
    // a blank line whose event name is set but whose data field is omitted
    // must dispatch with data "" so the client can reject it as a protocol
    // error instead of the frame vanishing.
    const { parser, frames } = makeParser();
    parser.push(utf8("event: named\n\n"));
    parser.end();
    assert.deepEqual(frames, [
      { event: "named", data: "", eventCount: 1, dataCount: 0 },
    ]);
  });

  it("resets the event name after a data-less frame dispatches", () => {
    // The data-less frame dispatches (round 5) and its event name is reset:
    // the following data-only frame is therefore named "message", not
    // "named". A blank line with neither an event name nor a data field
    // pending still dispatches nothing.
    const { parser, frames } = makeParser();
    parser.push(utf8("event: named\n\n"));
    parser.push(utf8("\n")); // bare blank line: nothing pending, dispatches nothing
    parser.push(utf8("data: x\n\n"));
    parser.end();
    assert.deepEqual(frames, [
      { event: "named", data: "", eventCount: 1, dataCount: 0 },
      { event: "message", data: "x", eventCount: 0, dataCount: 1 },
    ]);
  });

  it("dispatches a frame with an explicit empty data: field", () => {
    // Review round 4: "data:" with an empty value is a real field. The frame
    // must dispatch with data "" so the lookup client can reject the
    // unparseable payload instead of the frame silently disappearing and a
    // later complete resolving the lookup.
    const { parser, frames } = makeParser();
    parser.push(utf8("event: lookup_error\ndata:\n\n"));
    parser.end();
    assert.deepEqual(frames, [
      { event: "lookup_error", data: "", eventCount: 1, dataCount: 1 },
    ]);

    // The bare "data" line (no colon) is the same empty field.
    const bare = makeParser();
    bare.parser.push(utf8("event: named\ndata\n\n"));
    bare.parser.end();
    assert.deepEqual(bare.frames, [
      { event: "named", data: "", eventCount: 1, dataCount: 1 },
    ]);
  });

  it("ignores unknown field names and keeps id/retry out of frames", () => {
    const { parser, frames } = makeParser();
    parser.push(utf8("id: 42\nretry: 5000\nfoo: bar\nevent: accepted\ndata: {\"requestId\":\"r\"}\n\n"));
    parser.end();
    assert.deepEqual(frames, [
      { event: "accepted", data: "{\"requestId\":\"r\"}", eventCount: 1, dataCount: 1 },
    ], "id, retry and unknown fields reach neither count");
  });
});

// --- End-of-stream behaviour --------------------------------------------------------

describe("SseParser end()", () => {
  it("drops a frame left unterminated at end of stream", () => {
    // A frame is dispatched only by its blank line, never by end(): a
    // terminal event truncated at EOF stays invisible so the client can
    // report an interrupted lookup instead of resolving early.
    const { parser, frames } = makeParser();
    parser.push(utf8("event: complete\ndata: {\"card\":{},\"servedFrom\":\"stored\"}"));
    assert.deepEqual(frames, [], "not dispatched before end()");
    parser.end();
    assert.deepEqual(frames, [], "no dispatch without the terminating blank line");
  });

  it("drops a fixture terminal frame whose final newline is missing", () => {
    const stored = readBytes("wire/stored.sse");
    assert.equal(stored[stored.length - 1], 0x0a, "the fixture ends with a newline");
    const trimmed = stored.slice(0, stored.length - 1);
    const { parser, frames } = makeParser();
    parser.push(trimmed);
    parser.end();
    assert.deepEqual(
      frames.map((f) => f.event),
      ["accepted"],
      "only the frame with its blank line arrives; the truncated complete is dropped"
    );
  });

  it("flushes a partially received multi-byte character at end() without throwing", () => {
    const { parser, frames } = makeParser();
    const bytes = utf8("event: preview\ndata: {\"phrase\":\"делать\"}\n\n");
    const d = indexOfSequence(bytes, utf8("д"));
    // End the stream between the two bytes of "д": end() must flush the
    // decoder tail instead of dropping it, but the frame has no blank line,
    // so nothing is dispatched.
    parser.push(bytes.slice(0, d + 1));
    parser.end();

    assert.deepEqual(frames, [], "an unterminated frame is not dispatched at end()");
  });

  it("end() on an empty parser and a second end() are no-ops", () => {
    const { parser, frames } = makeParser();
    parser.end();
    parser.end();
    assert.deepEqual(frames, []);
  });

  it("push after end() throws", () => {
    const { parser } = makeParser();
    parser.end();
    assert.throws(() => parser.push(utf8("data: x\n\n")), /after end/);
  });

  it("requires an onFrame callback", () => {
    assert.throws(() => new SseParser(), TypeError);
  });
});

// --- Malformed UTF-8 (review round 6) -----------------------------------------------

describe("SseParser on malformed UTF-8", () => {
  // The contract fixture checker decodes streams with fatal UTF-8, so a
  // malformed sequence is a contract failure there and never reaches a
  // payload (contract/tests/contract.test.mjs: "invalid UTF-8 bytes
  // anywhere in the stream are a contract failure"). A browser's
  // TextDecoder is not fatal: it substitutes U+FFFD and keeps decoding.
  // These tests pin down that browser behaviour for the parser — a frame
  // carrying invalid bytes is still delivered with replacement characters
  // where the bytes were (one U+FFFD per invalid byte; three for a
  // surrogate encoded as ED A0 80, per the WHATWG rule for a 3-byte
  // sequence), the parser never throws, and the rest of the stream keeps
  // parsing — so the client's handling of a malformed upstream is
  // specified rather than accidental.

  const concatBytes = (parts) => {
    const out = new Uint8Array(parts.reduce((total, part) => total + part.length, 0));
    let at = 0;
    for (const part of parts) {
      out.set(part, at);
      at += part.length;
    }
    return out;
  };
  const byte = (...values) => Uint8Array.from(values);

  it("delivers a frame with a stray 0xFF byte as U+FFFD and keeps parsing the stream", () => {
    const { parser, frames } = makeParser();
    parser.push(
      concatBytes([
        utf8("event: accepted\ndata: {\"requestId\":\"r"),
        byte(0xff),
        utf8("1\"}\n\n"),
        utf8("event: complete\ndata: {\"card\":{},\"servedFrom\":\"stored\"}\n\n"),
      ])
    );
    parser.end();

    assert.equal(frames.length, 2, "the malformed frame is delivered, not dropped");
    assert.equal(frames[0].event, "accepted");
    assert.equal(frames[0].data, "{\"requestId\":\"r\uFFFD1\"}", "one U+FFFD replaces the invalid byte");
    assert.deepEqual(
      JSON.parse(frames[0].data),
      { requestId: "r\uFFFD1" },
      "the payload still parses as JSON for the client"
    );
    assert.equal(frames[1].event, "complete", "the rest of the stream keeps parsing");
    assert.deepEqual(JSON.parse(frames[1].data), { card: {}, servedFrom: "stored" });
  });

  it("replaces an encoded lone surrogate (ED A0 80) with three U+FFFDs, whole and byte-by-byte", () => {
    // The WHATWG rule: a surrogate code point encoded as a 3-byte
    // sequence is invalid, and the whole sequence is reported as errors —
    // three U+FFFDs. The same frames must come out whether the bytes
    // arrive in one chunk or one at a time.
    const streamBytes = concatBytes([utf8("data: ["), byte(0xed, 0xa0, 0x80), utf8("]\n\n")]);

    for (const feed of [
      (parser) => parser.push(streamBytes),
      (parser) => {
        for (const value of streamBytes) parser.push(new Uint8Array([value]));
      },
    ]) {
      const { parser, frames } = makeParser();
      feed(parser);
      parser.end();
      assert.deepEqual(
        frames,
        [{ event: "message", data: "[\uFFFD\uFFFD\uFFFD]", eventCount: 0, dataCount: 1 }],
        "three U+FFFDs replace the surrogate sequence, identically for every chunking"
      );
    }
  });

  it("replaces a multi-byte character cut off by a non-continuation byte with one U+FFFD", () => {
    // D0 is the lead byte of "д" (D0 B4); the following quote is not a
    // continuation byte, so the browser emits one U+FFFD for D0 and
    // rescans the rest — the payload stays parseable JSON.
    const { parser, frames } = makeParser();
    parser.push(concatBytes([utf8("event: preview\ndata: {\"p\":\""), byte(0xd0, 0x22, 0x7d), utf8("\n\n")]));
    parser.end();

    assert.equal(frames.length, 1, "the frame is delivered, not dropped");
    assert.equal(frames[0].data, "{\"p\":\"\uFFFD\"}");
    assert.deepEqual(JSON.parse(frames[0].data), { p: "\uFFFD" });
  });

  it("keeps a comment with invalid bytes a comment and does not disturb frames", () => {
    // The contract checker's fourth case: a stray 0xFF inside a comment
    // line. The browser replaces it with U+FFFD, the line still starts
    // with ":" and is ignored, and the following frames parse normally.
    const { parser, frames } = makeParser();
    parser.push(concatBytes([byte(0x3a, 0xff), utf8(" keep-alive\n\nevent: accepted\ndata: {\"requestId\":\"r\"}\n\n")]));
    parser.end();

    assert.deepEqual(frames, [
      { event: "accepted", data: "{\"requestId\":\"r\"}", eventCount: 1, dataCount: 1 },
    ]);
  });

  it("flushes a character truncated at end() without throwing and drops the frame", () => {
    // end() flushes the decoder tail: a lead byte whose continuation never
    // arrives becomes U+FFFD in the flushed text. The frame never got its
    // blank line, so it is dropped like any other unterminated frame — the
    // replacement character does not resurrect it.
    const { parser, frames } = makeParser();
    parser.push(concatBytes([utf8("event: preview\ndata: {\"p\":\""), byte(0xd0)]));
    parser.end();

    assert.deepEqual(frames, [], "an unterminated frame is not dispatched at end()");
  });
});