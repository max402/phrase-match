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
// - Lines are terminated by LF, CRLF or CR; a CRLF split across chunks (the
//   CR ends one chunk, the LF starts the next) is one terminator, not two.
// - Lines starting with ":" are comments and are ignored anywhere.
// - Field lines follow the SSE wire format: "field: value" with one optional
//   leading space stripped; a bare field name means an empty value.
// - A blank line dispatches the accumulated frame as {event, data}, where
//   data joins multiple "data:" lines with "\n". A frame that carries no
//   "data:" field at all is not dispatched; a frame with an explicit empty
//   "data:" field IS dispatched with data "" (review round 4), so a client
//   can see the frame and reject its malformed (unparseable) payload instead
//   of the frame silently disappearing. Unknown field names and unknown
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
        this.#eventName = value;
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
    // A frame is dispatched when it carries at least one "data:" field, even
    // when every value is empty (review round 4): "data:" with an empty value
    // is a real field, and the client must be able to reject the frame whose
    // data does not parse as JSON instead of the frame vanishing. A frame
    // with no data field at all is not dispatched.
    const hasData = this.#dataLines.length > 0;
    this.#dataLines = [];
    this.#eventName = "";
    if (!hasData) return;
    this.#onFrame({ event: event === "" ? "message" : event, data });
  }
}