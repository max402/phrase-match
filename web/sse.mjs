// PhraseMatch browser SSE parser (T-021).
//
// Incremental server-sent-events decoding for the lookup stream
// (docs/plan/poc-plan.md §4). Feed arbitrary byte chunks with push() and
// finish with end(); complete frames are delivered synchronously through the
// onFrame callback as soon as their terminating blank line arrives, so a
// client can render a preview while the response is still open.
//
// Contract behaviour:
// - UTF-8 is decoded incrementally, so multi-byte characters (Cyrillic source
//   text, German umlauts) may split across any chunk boundary.
// - Malformed UTF-8 is not fatal: as in the browser, an invalid sequence
//   decodes to U+FFFD replacement characters and decoding continues, so a
//   frame carrying invalid bytes is still delivered (the contract fixture
//   checker rejects such bytes with fatal decoding instead; review round 6).
// - Lines are terminated by LF, CRLF or CR; a CRLF split across chunks (the
//   CR ends one chunk, the LF starts the next) is one terminator, not two.
// - Lines starting with ":" are comments and are ignored anywhere.
// - Field lines follow the SSE wire format: "field: value" with one optional
//   leading space stripped; a bare field name means an empty value.
// - A blank line dispatches the accumulated frame as {event, data,
//   eventCount, dataCount}, where data joins multiple "data:" lines with
//   "\n", eventCount counts every "event:" line — an empty-valued one
//   included — and dataCount every "data:" line. A later "event:" line
//   overwrites the name and extra "data:" lines join, but neither hides the
//   duplicate it introduces: the contract's frame rule is exactly one event
//   field and one data field (contract/tests/contract.test.mjs), and the
//   lookup client rejects any other count from these counts (review round 8).
//   Comment lines and ignored field names are in neither count. A frame is
//   dispatched whenever it carries a "data:" field — even one with an empty value
//   (review round 4) — or an "event:" line, even with no "data:" field at
//   all (review round 5); in the latter case data is "". The frame must not
//   silently disappear: a terminal `complete` or `lookup_error` that omits
//   its data field has to reach the client so it can reject the malformed
//   frame instead of letting a later terminal resolve the lookup. Whether an
//   "event:" line was present is answered by the event count, never by the
//   surviving name: an explicitly empty "event:" line is a field, so a frame
//   carrying one dispatches with an empty event name — the name defaults to
//   "message" only when no "event:" line was seen — and the client rejects the
//   empty name (review round 9). A blank line with neither an event name nor a
//   data field pending dispatches nothing. Unknown field names and unknown
//   event names pass through untouched (forward compatibility, poc-plan §4).
// - A frame is dispatched only once its terminating blank line has arrived:
//   end() flushes a pending decoder tail and processes an unterminated final
//   line, but a frame accumulated without a trailing blank line is dropped,
//   so a terminal event truncated at EOF stays invisible to the client.

export class SseParser {
  #onFrame;
  #decoder = new TextDecoder("utf-8");
  #buffer = "";
  #pendingCR = false;
  #eventName = "";
  #eventCount = 0;
  #dataLines = [];
  #ended = false;

  /**
   * @param {(frame: {event: string, data: string}) => void} onFrame
   *   Called synchronously for each complete frame, in wire order.
   */
  constructor(onFrame) {
    if (typeof onFrame !== "function") {
      throw new TypeError("SseParser requires an onFrame callback");
    }
    this.#onFrame = onFrame;
  }

  /**
   * Feed one chunk of the stream. Accepts Uint8Array (decoded incrementally
   * as UTF-8) or a string (already decoded, e.g. in tests).
   */
  push(chunk) {
    if (this.#ended) throw new Error("SseParser: push() after end()");
    if (chunk == null) return;
    const text =
      typeof chunk === "string" ? chunk : this.#decoder.decode(chunk, { stream: true });
    this.#feed(text);
  }

  /**
   * Signal end of stream: flush the decoder and process an unterminated
   * final line. A frame accumulated without its trailing blank line is
   * dropped, not dispatched.
   */
  end() {
    if (this.#ended) return;
    this.#ended = true;
    const tail = this.#decoder.decode();
    this.#feed(tail);
    if (this.#buffer !== "") {
      // An unterminated final line is still a line (SSE end-of-file rule).
      const line = this.#buffer;
      this.#buffer = "";
      this.#processLine(line);
    }
    this.#pendingCR = false;
    // No trailing #dispatch(): a frame is delivered only by its blank line,
    // never by end of stream (review round 1).
  }

  #feed(text) {
    // An empty chunk never consumes a pending CR: a CR ending one chunk, an
    // empty chunk and an LF starting the next is still one CRLF terminator,
    // not a manufactured blank line (review round 1).
    if (text === "") return;
    if (this.#pendingCR) {
      // A CR ended the previous chunk; a leading LF here completes that CRLF
      // instead of starting a new empty line.
      this.#pendingCR = false;
      if (text.startsWith("\n")) {
        text = text.slice(1);
        if (text === "") return;
      }
    }
    this.#buffer += text;

    let pos = 0;
    while (pos < this.#buffer.length) {
      const nl = this.#buffer.indexOf("\n", pos);
      const cr = this.#buffer.indexOf("\r", pos);
      if (cr !== -1 && (nl === -1 || cr < nl)) {
        this.#processLine(this.#buffer.slice(pos, cr));
        pos = cr + 1;
        if (pos >= this.#buffer.length) {
          // The CR is the last byte seen so far: it may be followed by an LF
          // in the next chunk. Defer until then.
          this.#pendingCR = true;
          break;
        }
        if (this.#buffer[pos] === "\n") pos += 1;
      } else if (nl !== -1) {
        this.#processLine(this.#buffer.slice(pos, nl));
        pos = nl + 1;
      } else {
        break; // no terminator yet; keep the tail for the next chunk
      }
    }
    this.#buffer = this.#buffer.slice(pos);
  }

  #processLine(line) {
    if (line === "") {
      this.#dispatch();
      return;
    }
    if (line.startsWith(":")) return; // comment

    let field = line;
    let value = "";
    const colon = line.indexOf(":");
    if (colon !== -1) {
      field = line.slice(0, colon);
      value = line.slice(colon + 1);
      if (value.startsWith(" ")) value = value.slice(1); // strip one leading space
    }

    switch (field) {
      case "event":
        // Every "event:" line counts, an empty-valued one included: a later
        // line overwrites the name but cannot undo the earlier field's
        // existence (review round 8).
        this.#eventName = value;
        this.#eventCount += 1;
        break;
      case "data":
        this.#dataLines.push(value);
        break;
      // "id" and "retry" carry no behaviour for this contract and unknown
      // fields are ignored, so all other names fall through.
      default:
        break;
    }
  }

  #dispatch() {
    const data = this.#dataLines.join("\n");
    const event = this.#eventName;
    const dataCount = this.#dataLines.length;
    const eventCount = this.#eventCount;
    // A frame is dispatched when it carried at least one "data:" field, even
    // when every value is empty (review round 4), or at least one "event:"
    // line even with no data field at all (review round 5): the frame must
    // reach the client so it can reject the malformed payload — or the
    // missing field — instead of the frame vanishing and a later terminal
    // event silently resolving the lookup. Whether an "event:" line was
    // present is answered by the count, not by the surviving name: an
    // explicitly empty "event:" line names no event, and dropping it as
    // though it were absent let a blank-line-terminated "lookup_error" end
    // with no frame at all (review round 9). A blank line with neither
    // pending dispatches nothing. The name defaults to "message" only when
    // no "event:" line was seen, so an empty name stays empty for the client
    // to reject. The dispatched frame carries both field counts so the client
    // can apply the contract's one-event-one-data frame rule even where a
    // duplicate field is invisible in {event, data} alone (review round 8).
    this.#dataLines = [];
    this.#eventName = "";
    this.#eventCount = 0;
    if (eventCount === 0 && dataCount === 0) return;
    this.#onFrame({
      event: eventCount === 0 ? "message" : event,
      data,
      eventCount,
      dataCount,
    });
  }
}