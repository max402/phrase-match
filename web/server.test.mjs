// Tests for the browser companion (T-015): web/server.mjs, the proxy
// behaviour the ticket requires, and the supersession-safe submission
// session in web/app.mjs. Runs offline on Node 24:
//
//   node --test web/server.test.mjs        (or web/*.test.mjs)
//
// Every proxy test runs against a controlled mock upstream started on an
// ephemeral port, which records the requests that reach it (method, path,
// headers, parsed phrase), holds chosen streams open, counts hits on its
// redirect destination, and reports when a held connection closes. The
// standalone manual-browser mode is:
//
//   node web/server.test.mjs --serve-mock
//
// which serves the real companion on http://127.0.0.1:4173 against the mock
// upstream, so supersession and redirect checks can be repeated in a real
// browser: the phrases "hold…" hold their stream open, and
// "redirect307"/"redirect308" answer with that redirect.

import { createServer, request as httpRequest } from "node:http";
import { connect } from "node:net";
import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import assert from "node:assert/strict";

import {
  LOOKUP_ROUTE,
  MAX_REQUEST_BYTES,
  STATIC_ROUTES,
  parseBackendUrl,
  startProxy,
} from "./server.mjs";
import { createSession } from "./app.mjs";
import { AbortLookupError, HttpLookupError, StreamLookupError, lookup } from "./lookup-client.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));

/** The shared wire fixture the mock upstream replays for its default case. */
const GENERATED_SSE = readFileSync(
  path.resolve(here, "..", "contract", "fixtures", "wire", "generated.sse"),
  "utf8"
);

const lookupBody = (phrase) =>
  JSON.stringify({ phrase, sourceLanguage: "ru", targetLanguages: ["de", "en"] });

// --- helpers ------------------------------------------------------------------

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function waitFor(predicate, { timeoutMs = 3000, intervalMs = 5 } = {}) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    if (predicate()) return;
    if (Date.now() >= deadline) throw new Error("waitFor: the condition never became true");
    await delay(intervalMs);
  }
}

function listen(server, port = 0) {
  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(port, "127.0.0.1", () => {
      server.removeListener("error", reject);
      resolve(server.address().port);
    });
  });
}

function close(server) {
  return new Promise((resolve) => {
    server.close(() => resolve());
    server.closeAllConnections?.();
  });
}

function sseFrame(event, data) {
  return `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
}

const HOLD_ACCEPTED = { requestId: "00000000-0000-4000-8000-00000000000a" };
const HOLD_PREVIEW = {
  meaning: "Held provisional meaning for the supersession checks.",
  language: "de",
  variant: {
    phrase: "ein gehaltener Probevariant",
    register: "mock",
    closenessNote: "Mock preview used by the held-stream cases.",
    example: "Eine hold, damit der Stream offen bleibt.",
  },
};

/**
 * A controlled mock backend.
 *
 * - GET /health answers the liveness body (the proxy must not forward it).
 * - POST /api/v1/lookups routes on the submitted phrase:
 *   - "hold…": accepted + preview, then held open until the client goes
 *     away; each held connection records `closed` and a promise that
 *     resolves when the upstream sees the connection close.
 *   - "redirect307"/"redirect308": a 307/308 to /redirected.
 *   - "fail503": the contract's busy envelope.
 *   - anything else: the shared generated.sse fixture, frame by frame.
 * - POST /redirected: counted, so a replayed POST is visible.
 *
 * Every arriving request is recorded in `requests` with its method, path,
 * headers and parsed phrase, so tests can assert what never reached here.
 */
function createMockUpstream() {
  const requests = [];
  const redirectHits = [];
  const heldConnections = [];
  let heldOpen = 0;

  const server = createServer((req, res) => {
    const chunks = [];
    req.on("data", (chunk) => chunks.push(chunk));
    req.on("end", () => {
      const body = Buffer.concat(chunks).toString("utf8");
      const pathname = (req.url ?? "/").split("?", 1)[0];
      let phrase = null;
      try {
        phrase = JSON.parse(body).phrase ?? null;
      } catch {
        // A non-JSON body is recorded as null; routing falls through.
      }
      requests.push({ method: req.method, pathname, headers: req.headers, phrase });

      const json = (status, payload) => {
        const text = JSON.stringify(payload);
        res.writeHead(status, {
          "content-type": "application/json; charset=utf-8",
          "content-length": Buffer.byteLength(text),
        });
        res.end(text);
      };

      if (req.method === "GET" && pathname === "/health") {
        json(200, { status: "ok" });
        return;
      }
      if (req.method === "POST" && pathname === "/redirected") {
        redirectHits.push({ method: req.method, headers: req.headers });
        json(200, { redirected: true });
        return;
      }
      if (req.method !== "POST" || pathname !== LOOKUP_ROUTE) {
        json(404, { code: "not_found", message: "Mock: no such route.", retryable: false });
        return;
      }

      const phraseText = typeof phrase === "string" ? phrase : "";

      if (phraseText.startsWith("hold")) {
        res.writeHead(200, {
          "content-type": "text/event-stream; charset=utf-8",
          "cache-control": "no-store",
        });
        res.write(sseFrame("accepted", HOLD_ACCEPTED));
        res.write(sseFrame("preview", HOLD_PREVIEW));
        const connection = { closed: false };
        connection.closedPromise = new Promise((resolve) => {
          connection.resolveClosed = resolve;
        });
        heldConnections.push(connection);
        heldOpen += 1;
        res.on("close", () => {
          if (res.writableEnded) return;
          connection.closed = true;
          heldOpen -= 1;
          connection.resolveClosed();
        });
        // Held open: no end() until the client (the proxy) goes away.
        return;
      }

      if (phraseText === "redirect307" || phraseText === "redirect308") {
        res.writeHead(phraseText === "redirect307" ? 307 : 308, {
          location: "/redirected",
          "content-type": "text/plain; charset=utf-8",
        });
        res.end("redirecting");
        return;
      }

      if (phraseText === "fail503") {
        json(503, { code: "busy", message: "The mock backend is busy.", retryable: true });
        return;
      }

      // Default: replay the shared generated fixture frame by frame, so the
      // real lookup client can consume a contract-valid stream end to end.
      res.writeHead(200, {
        "content-type": "text/event-stream; charset=utf-8",
        "cache-control": "no-store",
      });
      const blocks = GENERATED_SSE.split("\n\n");
      let index = 0;
      const writeNext = () => {
        if (res.writableEnded) return;
        if (index >= blocks.length) {
          res.end();
          return;
        }
        res.write(`${blocks[index]}\n\n`);
        index += 1;
        setTimeout(writeNext, 5);
      };
      writeNext();
      res.on("close", () => {
        if (!res.writableEnded) res.destroy();
      });
    });
  });

  return {
    server,
    requests,
    redirectHits,
    heldConnections,
    get heldOpen() {
      return heldOpen;
    },
    close: () => close(server),
  };
}

/** Start a mock upstream plus a proxy pointed at it; tear both down after. */
async function withProxy(run, { backendUrl } = {}) {
  const mock = createMockUpstream();
  const mockPort = await listen(mock.server);
  const proxy = await startProxy({
    backendUrl: backendUrl ?? `http://127.0.0.1:${mockPort}`,
    port: 0,
  });
  const context = { mock, mockPort, proxy, proxyPort: proxy.port };
  try {
    await run(context);
  } finally {
    await proxy.close();
    await mock.close();
  }
}

/** One HTTP request with fully controlled headers (Host, Origin, …). */
function rawRequest(port, { method = "GET", pathname = "/", headers = {}, body } = {}) {
  return new Promise((resolve, reject) => {
    const req = httpRequest({ host: "127.0.0.1", port, method, path: pathname, headers }, (res) => {
      const chunks = [];
      res.on("data", (chunk) => chunks.push(chunk));
      res.on("end", () =>
        resolve({
          status: res.statusCode,
          headers: res.headers,
          body: Buffer.concat(chunks).toString("utf8"),
        })
      );
      res.on("error", reject);
    });
    req.on("error", reject);
    req.end(body);
  });
}

/**
 * A streaming POST whose first *complete* SSE frame (terminated by a blank
 * line) is delivered as soon as it arrives, and whose client side can be
 * destroyed mid-stream to simulate the browser going away.
 *
 * The whole response is buffered from the first byte: a second listener
 * attached after the response event can miss the chunks the socket already
 * emitted in that same tick, so `bodyPromise` is the way to read the full
 * body.
 */
function streamPost(port, { phrase, headers = {}, pathname = LOOKUP_ROUTE } = {}) {
  let resolveResponse;
  const responsePromise = new Promise((resolve) => {
    resolveResponse = resolve;
  });
  let resolveFrame;
  const firstFrame = new Promise((resolve) => {
    resolveFrame = resolve;
  });
  let resolveBody;
  let rejectBody;
  const bodyPromise = new Promise((resolve, reject) => {
    resolveBody = resolve;
    rejectBody = reject;
  });
  // A stream the test destroys mid-flight settles nobody; keep that
  // rejection from surfacing as unhandled.
  bodyPromise.catch(() => {});
  const chunks = [];
  let buffer = "";
  let frameDone = false;
  const req = httpRequest(
    {
      host: "127.0.0.1",
      port,
      method: "POST",
      path: pathname,
      headers: {
        "content-type": "application/json",
        accept: "text/event-stream",
        ...headers,
      },
    },
    (res) => {
      resolveResponse(res);
      res.on("data", (chunk) => {
        chunks.push(chunk);
        if (frameDone) return;
        buffer += chunk.toString("utf8");
        const blank = buffer.indexOf("\n\n");
        if (blank !== -1) {
          frameDone = true;
          resolveFrame(buffer.slice(0, blank + 2));
        }
      });
      res.on("end", () => resolveBody(Buffer.concat(chunks).toString("utf8")));
      res.on("error", rejectBody);
    }
  );
  req.on("error", rejectBody);
  req.end(lookupBody(phrase));
  return {
    responsePromise,
    firstFrame,
    bodyPromise,
    destroy: () => req.destroy(),
    req,
  };
}

/**
 * A POST over a bare socket with no Host header at all (http.request always
 * fills one in, even from an empty string), answered by the whole response
 * because the request asks for Connection: close.
 */
function postWithoutHost(port, body) {
  return new Promise((resolve, reject) => {
    const payload = Buffer.from(body);
    const raw =
      `POST ${LOOKUP_ROUTE} HTTP/1.0\r\n` +
      `Content-Type: application/json\r\n` +
      `Content-Length: ${payload.length}\r\n` +
      `Connection: close\r\n` +
      `\r\n`;
    const socket = connect(port, "127.0.0.1", () => socket.end(raw + payload));
    let data = "";
    socket.on("data", (chunk) => {
      data += chunk.toString("utf8");
    });
    socket.on("error", reject);
    socket.on("close", () => resolve(data));
  });
}


// --- test doubles for the session tests ---------------------------------------

function recordingView(log) {
  return {
    setStatus: (text) => log.push(["status", text]),
    showPreview: (preview) => log.push(["preview", preview.meaning]),
    showCard: (card) => log.push(["card", card.content.source.phrase]),
    clearResult: () => log.push(["clear"]),
    showError: (text) => log.push(["error", text]),
  };
}

function previewPayload(meaning) {
  return {
    meaning,
    language: "de",
    variant: {
      phrase: `variante für ${meaning}`,
      register: "test",
      closenessNote: "Test variant.",
      example: "Ein Testbeispiel.",
    },
  };
}

function cardPayload(phrase) {
  return {
    content: {
      source: { phrase, language: "ru" },
      meaning: `Meaning of ${phrase}.`,
      targets: [],
      usageNotes: [],
      origin: { status: "unknown", note: "Test origin." },
    },
  };
}

// --- standalone --serve-mock mode ----------------------------------------------

async function serveMockMode() {
  const mock = createMockUpstream();
  const mockPort = await listen(mock.server);
  let proxy;
  try {
    proxy = await startProxy({ backendUrl: `http://127.0.0.1:${mockPort}`, port: 4173 });
  } catch (cause) {
    console.error(`Could not start the companion on port 4173: ${cause?.message ?? cause}`);
    console.error("Is another copy of the companion already running?");
    await mock.close();
    process.exitCode = 1;
    return;
  }
  console.log(`Mock upstream on http://127.0.0.1:${mockPort}; companion on http://127.0.0.1:${proxy.port}`);
  console.log("Phrases:");
  console.log("  anything else   streams the shared generated.sse fixture (a full card)");
  console.log("  hold…           sends accepted + preview, then holds the stream open");
  console.log("                  (submit one held phrase, then another: the first");
  console.log("                  upstream stream must close and only the second can update)");
  console.log("  redirect307     answers 307 to /redirected (zero POSTs there)");
  console.log("  redirect308     answers 308 to /redirected (zero POSTs there)");
  console.log("  fail503         answers the busy envelope");
  const shutdown = () => {
    Promise.allSettled([proxy.close(), mock.close()]).then(() => process.exit(0));
  };
  process.on("SIGINT", shutdown);
  process.on("SIGTERM", shutdown);
}

// --- tests ----------------------------------------------------------------------

if (process.argv.includes("--serve-mock")) {
  await serveMockMode();
} else {
  describe("companion server: backend URL validation", () => {
    it("accepts loopback http origins", () => {
      assert.equal(parseBackendUrl("http://127.0.0.1:8080"), "http://127.0.0.1:8080");
      assert.equal(parseBackendUrl("http://localhost:9"), "http://localhost:9");
      assert.equal(parseBackendUrl("http://127.0.0.1:8080/"), "http://127.0.0.1:8080");
      assert.equal(parseBackendUrl("http://[::1]:8080"), "http://[::1]:8080");
    });

    it("refuses non-loopback, non-http and path-carrying URLs", () => {
      assert.throws(() => parseBackendUrl("http://example.com:8080"), /loopback/);
      assert.throws(() => parseBackendUrl("https://127.0.0.1:8080"), /http URL/);
      assert.throws(() => parseBackendUrl("http://127.0.0.1:8080/api"), /bare origin/);
      assert.throws(() => parseBackendUrl("not a url"), /not a URL/);
    });
  });

  describe("companion proxy: routes", () => {
    it("serves every allowlisted static route and nothing else", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        for (const [pathname, [file, contentType]] of Object.entries(STATIC_ROUTES)) {
          const res = await rawRequest(proxyPort, { pathname });
          assert.equal(res.status, 200, `${pathname} should be served`);
          assert.equal(res.headers["content-type"], contentType, pathname);
          assert.ok(res.body.length > 0, `${pathname} should have a body`);
          assert.equal(
            res.body,
            readFileSync(path.join(here, file), "utf8"),
            `${pathname} should serve ${file}`
          );
        }
        // The proxy's own source is not a static route.
        assert.equal((await rawRequest(proxyPort, { pathname: "/server.mjs" })).status, 404);
        assert.equal((await rawRequest(proxyPort, { pathname: "/server.test.mjs" })).status, 404);
        // No traversal or query trick leaves the allowlist.
        assert.equal((await rawRequest(proxyPort, { pathname: "/../server.mjs" })).status, 404);
        assert.equal((await rawRequest(proxyPort, { pathname: "/index.html/../server.mjs" })).status, 404);
        assert.equal((await rawRequest(proxyPort, { pathname: "/?next=/server.mjs" })).status, 200);
        // Unknown routes are refused here with the contract envelope.
        const missing = await rawRequest(proxyPort, { pathname: "/nope" });
        assert.equal(missing.status, 404);
        assert.equal(JSON.parse(missing.body).code, "not_found");
        // Backend routes are not forwarded wholesale: /health stays here.
        assert.equal((await rawRequest(proxyPort, { pathname: "/health" })).status, 404);
        assert.equal((await rawRequest(proxyPort, { method: "POST", pathname: "/api/v1/cards", body: "{}" })).status, 404);
        // Methods: static routes are GET/HEAD only, the lookup route POST only.
        assert.equal((await rawRequest(proxyPort, { method: "POST", pathname: "/index.html", body: "" })).status, 405);
        assert.equal((await rawRequest(proxyPort, { pathname: LOOKUP_ROUTE })).status, 405);
        // None of the above ever reached the upstream.
        assert.deepEqual(mock.requests, []);
      });
    });

    it("refuses an oversized lookup body with the contract envelope", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const res = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ phrase: "x".repeat(MAX_REQUEST_BYTES) }),
        });
        assert.equal(res.status, 413);
        assert.equal(JSON.parse(res.body).code, "payload_too_large");
        assert.deepEqual(mock.requests, []);
      });
    });
  });

  describe("companion proxy: Host and Origin", () => {
    it("never forwards a request whose Host is refused", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const wrongHost = await rawRequest(proxyPort, {
          pathname: "/",
          headers: { Host: "evil.example:4173" },
        });
        assert.equal(wrongHost.status, 403);
        assert.equal(JSON.parse(wrongHost.body).code, "forbidden_origin");

        const wrongPort = await rawRequest(proxyPort, {
          pathname: "/",
          headers: { Host: `127.0.0.1:${proxyPort + 1}` },
        });
        assert.equal(wrongPort.status, 403);

        // A request with no Host header at all is refused too.
        const missingHost = await postWithoutHost(proxyPort, lookupBody("fail503"));
        assert.match(missingHost, /^HTTP\/1\.[01] 403/);

        // This service's own loopback names are accepted.
        assert.equal(
          (await rawRequest(proxyPort, { pathname: "/", headers: { Host: `localhost:${proxyPort}` } })).status,
          200
        );
        assert.deepEqual(mock.requests, []);
      });
    });

    it("never forwards a request whose Origin is refused", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const refused = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { origin: "http://evil.example" },
          body: lookupBody("hold"),
        });
        assert.equal(refused.status, 403);
        assert.equal(JSON.parse(refused.body).code, "forbidden_origin");

        const nullOrigin = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { origin: "null" },
          body: lookupBody("hold"),
        });
        assert.equal(nullOrigin.status, 403);

        // The service's own origin, and no Origin at all, are accepted.
        const own = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { origin: `http://127.0.0.1:${proxyPort}` },
          body: lookupBody("fail503"),
        });
        assert.equal(own.status, 503);
        const none = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          body: lookupBody("fail503"),
        });
        assert.equal(none.status, 503);

        // Only the two accepted POSTs reached the upstream.
        assert.equal(mock.requests.length, 2);
        assert.ok(mock.requests.every((request) => request.pathname === LOOKUP_ROUTE));
      });
    });

    it("rebuilds the upstream request: backend Host, allowlisted headers, no browser Origin", async () => {
      await withProxy(async ({ mock, mockPort, proxyPort }) => {
        const res = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: {
            "content-type": "application/json",
            accept: "text/event-stream",
            origin: `http://127.0.0.1:${proxyPort}`,
            cookie: "session=abc",
            authorization: "Bearer secret",
            "x-forwarded-for": "203.0.113.9",
            "x-api-key": "do-not-forward",
          },
          body: lookupBody("shape check"),
        });
        assert.equal(res.status, 200);
        assert.equal(res.headers["content-type"], "text/event-stream; charset=utf-8");
        assert.ok(res.body.includes("event: complete"));

        assert.equal(mock.requests.length, 1);
        const upstream = mock.requests[0];
        assert.equal(upstream.method, "POST");
        assert.equal(upstream.pathname, LOOKUP_ROUTE);
        // The upstream Host is built from the configured backend URL.
        assert.equal(upstream.headers.host, `127.0.0.1:${mockPort}`);
        // The browser's Origin is left off the upstream request.
        assert.equal(upstream.headers.origin, undefined);
        // Only the allowlist is forwarded.
        assert.equal(upstream.headers["content-type"], "application/json");
        assert.equal(upstream.headers.accept, "text/event-stream");
        assert.equal(upstream.headers.cookie, undefined);
        assert.equal(upstream.headers.authorization, undefined);
        assert.equal(upstream.headers["x-forwarded-for"], undefined);
        assert.equal(upstream.headers["x-api-key"], undefined);
        assert.equal(upstream.phrase, "shape check");
      });
    });

    it("the real lookup client consumes the proxied stream end to end", async () => {
      await withProxy(async ({ proxyPort }) => {
        const fetchImpl = (url, init) => fetch(`http://127.0.0.1:${proxyPort}${url}`, init);
        const result = await lookup("делать из мухи слона", { fetchImpl });
        assert.equal(result.servedFrom, "generated");
        assert.equal(result.card.content.source.phrase, "делать из мухи слона");
        assert.deepEqual(
          result.card.content.targets.map((target) => target.language),
          ["de", "en"]
        );
      });
    });
  });

  describe("companion proxy: streaming, cancellation, supersession", () => {
    it("delivers one complete frame while the upstream stays open (AC4)", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const stream = streamPost(proxyPort, { phrase: "hold-one" });
        const res = await stream.responsePromise;
        assert.equal(res.statusCode, 200);
        assert.equal(res.headers["content-type"], "text/event-stream; charset=utf-8");

        const frame = await stream.firstFrame;
        // One complete frame (blank-line terminated) reached the client…
        assert.match(frame, /event: accepted\ndata: \{.+\}\n\n/);
        assert.ok(frame.includes("event: accepted"));
        // …while the upstream connection is still held open.
        assert.equal(mock.heldOpen, 1);
        assert.equal(mock.heldConnections[0].closed, false);

        stream.destroy();
      });
    });

    it("closing the client closes the upstream stream (AC6)", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const stream = streamPost(proxyPort, { phrase: "hold-two" });
        await stream.responsePromise;
        await stream.firstFrame;
        assert.equal(mock.heldOpen, 1);

        stream.destroy(); // the browser went away mid-stream
        await mock.heldConnections[0].closedPromise;
        assert.equal(mock.heldConnections[0].closed, true);
        assert.equal(mock.heldOpen, 0);
        assert.equal(mock.requests.length, 1); // no second POST, no replay
      });
    });

    it("an aborted lookup() closes the upstream stream (AC6)", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        const fetchImpl = (url, init) => fetch(`http://127.0.0.1:${proxyPort}${url}`, init);
        const controller = new AbortController();
        const pending = lookup("hold-three", { signal: controller.signal, fetchImpl });
        await waitFor(() => mock.heldOpen === 1);

        controller.abort();
        await assert.rejects(pending, (error) => error instanceof AbortLookupError);
        await mock.heldConnections[0].closedPromise;
        assert.equal(mock.heldConnections[0].closed, true);
      });
    });

    it("supersession closes the earlier upstream while the later completes (AC6)", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        // A: held open. B: the full fixture stream.
        const a = streamPost(proxyPort, { phrase: "hold-a" });
        await a.responsePromise;
        await a.firstFrame;
        assert.equal(mock.heldOpen, 1);

        const b = streamPost(proxyPort, { phrase: "make-mountain" });
        const bRes = await b.responsePromise;
        const bBody = await b.bodyPromise;
        assert.equal(bRes.statusCode, 200, `B should be served, got:\n${bBody.slice(0, 400)}`);
        assert.ok(bBody.includes("event: accepted"), `B body:\n${bBody.slice(0, 400)}`);
        assert.ok(bBody.includes("event: preview"));
        assert.ok(bBody.includes("event: complete"));

        // The browser supersedes A: its connection is destroyed.
        a.destroy();
        await mock.heldConnections[0].closedPromise;
        assert.equal(mock.heldConnections[0].closed, true);
        assert.equal(mock.heldOpen, 0);
        // Exactly two POSTs upstream: A and B, no replays.
        assert.equal(mock.requests.length, 2);
        assert.deepEqual(
          mock.requests.map((request) => request.phrase),
          ["hold-a", "make-mountain"]
        );
      });
    });

    it("forwards a backend 503 envelope untouched", async () => {
      await withProxy(async ({ proxyPort }) => {
        const res = await rawRequest(proxyPort, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { "content-type": "application/json" },
          body: lookupBody("fail503"),
        });
        assert.equal(res.status, 503);
        assert.equal(res.headers["content-type"], "application/json; charset=utf-8");
        assert.deepEqual(JSON.parse(res.body), {
          code: "busy",
          message: "The mock backend is busy.",
          retryable: true,
        });
      });
    });

    it("answers a typed 502 when the backend is unreachable", async () => {
      const dead = createServer();
      const deadPort = await listen(dead);
      await close(dead);
      const proxy = await startProxy({ backendUrl: `http://127.0.0.1:${deadPort}`, port: 0 });
      try {
        const res = await rawRequest(proxy.port, {
          method: "POST",
          pathname: LOOKUP_ROUTE,
          headers: { "content-type": "application/json" },
          body: lookupBody("anything"),
        });
        assert.equal(res.status, 502);
        const envelope = JSON.parse(res.body);
        assert.equal(envelope.code, "backend_unavailable");
        assert.equal(envelope.retryable, true);
      } finally {
        await proxy.close();
      }
    });
  });

  describe("companion proxy: 307/308 without a second POST (AC8)", () => {
    it("forwards the redirect as-is and never replays the POST", async () => {
      await withProxy(async ({ mock, proxyPort }) => {
        for (const [phrase, status] of [
          ["redirect307", 307],
          ["redirect308", 308],
        ]) {
          const res = await rawRequest(proxyPort, {
            method: "POST",
            pathname: LOOKUP_ROUTE,
            headers: { "content-type": "application/json" },
            body: lookupBody(phrase),
          });
          assert.equal(res.status, status, phrase);
          assert.equal(res.headers.location, "/redirected");
          // Give any (wrongly) following proxy a chance to issue the second
          // POST, then check the redirect destination saw nothing.
          await delay(50);
          assert.deepEqual(mock.redirectHits, [], `${phrase} was replayed`);
          assert.ok(
            mock.requests.every((request) => request.pathname === LOOKUP_ROUTE),
            `${phrase} reached a path outside the lookup route`
          );
        }
      });
    });

    it("an opaqueredirect (status 0) renders a useful redirect error", async () => {
      const log = [];
      const session = createSession({
        ...recordingView(log),
        // Native fetch with redirect:"manual" reports a 307/308 as an
        // opaqueredirect response: status 0, no body, no replay. The lookup
        // client surfaces that as an HttpLookupError with status 0.
        lookupImpl: () => Promise.reject(new HttpLookupError({ status: 0 })),
      });
      await session.submit("redirect307");
      const errors = log.filter((entry) => entry[0] === "error").map((entry) => entry[1]);
      assert.equal(errors.length, 1);
      assert.match(errors[0], /redirect/i);
      assert.match(errors[0], /307/);
      assert.match(errors[0], /308/);
      assert.ok(log.some((entry) => entry[0] === "status" && entry[1] === "Lookup failed."));
    });
  });

  describe("companion session: supersession and failure (AC7)", () => {
    it("a superseded response cannot repaint the current result", async () => {
      const log = [];
      const calls = [];
      const session = createSession({
        ...recordingView(log),
        lookupImpl: (phrase, { signal, onEvent }) => {
          const call = { phrase, signal, onEvent };
          call.promise = new Promise((resolve, reject) => {
            call.resolve = resolve;
            call.reject = reject;
          });
          calls.push(call);
          return call.promise;
        },
      });

      const first = session.submit("первый запрос");
      const second = session.submit("второй запрос");
      assert.equal(calls.length, 2);
      // Supersession aborts the earlier submission's own controller.
      assert.equal(calls[0].signal.aborted, true);
      assert.equal(calls[1].signal.aborted, false);

      // The current submission streams to completion.
      calls[1].onEvent("accepted", { requestId: "00000000-0000-4000-8000-00000000000b" });
      calls[1].onEvent("preview", previewPayload("second"));
      calls[1].onEvent("complete", { card: cardPayload("второй запрос"), servedFrom: "generated" });
      calls[1].resolve({ card: cardPayload("второй запрос"), servedFrom: "generated" });
      await second;

      // Late frames and the late abort rejection of the superseded lookup
      // arrive now; none of them may touch the current result.
      calls[0].onEvent("accepted", { requestId: "00000000-0000-4000-8000-00000000000a" });
      calls[0].onEvent("preview", previewPayload("first"));
      calls[0].onEvent("complete", { card: cardPayload("первый запрос"), servedFrom: "stored" });
      calls[0].reject(new AbortLookupError());
      await first;

      const cards = log.filter((entry) => entry[0] === "card").map((entry) => entry[1]);
      assert.deepEqual(cards, ["второй запрос"]);
      assert.deepEqual(
        log.filter((entry) => entry[0] === "preview").map((entry) => entry[1]),
        ["second"]
      );
      assert.ok(!log.some((entry) => String(entry[1] ?? "").includes("первый")));
      assert.equal(log.at(-1)[0], "status");
      assert.equal(log.at(-1)[1], "Lookup complete.");
    });

    it("a stream error clears the provisional display and presents the error", async () => {
      const log = [];
      let captured = null;
      const session = createSession({
        ...recordingView(log),
        lookupImpl: (phrase, { onEvent }) =>
          new Promise((resolve, reject) => {
            captured = { onEvent, resolve, reject };
          }),
      });
      const pending = session.submit("неизвестная фраза");
      captured.onEvent("preview", previewPayload("first"));
      captured.onEvent("lookup_error", {
        code: "unsupported_phrase",
        message: "Phrase is not in the seed data.",
        retryable: false,
      });
      captured.reject(
        new StreamLookupError({
          code: "unsupported_phrase",
          message: "Phrase is not in the seed data.",
          retryable: false,
        })
      );
      await pending;

      const kinds = log.map((entry) => entry[0]);
      assert.ok(kinds.includes("preview"), "the preview was shown first");
      assert.ok(kinds.indexOf("clear") > kinds.indexOf("preview"), "the failure cleared the preview");
      const errors = log.filter((entry) => entry[0] === "error").map((entry) => entry[1]);
      assert.equal(errors.length, 1);
      assert.match(errors[0], /Phrase is not in the seed data/);
      assert.match(errors[0], /unsupported_phrase/);
      assert.ok(!errors[0].includes("retried"), "a non-retryable error says so");
      assert.equal(log.at(-1)[1], "Lookup failed.");
    });

    it("a transport failure clears the provisional display", async () => {
      const log = [];
      const session = createSession({
        ...recordingView(log),
        lookupImpl: (_phrase, { onEvent }) =>
          new Promise((_resolve, reject) => {
            onEvent("preview", previewPayload("first"));
            queueMicrotask(() => reject(new Error("The lookup stream failed.")));
          }),
      });
      await session.submit("break");
      const kinds = log.map((entry) => entry[0]);
      assert.ok(kinds.includes("preview") && kinds.includes("clear"));
      assert.ok(kinds.indexOf("clear") > kinds.indexOf("preview"));
    });
  });
}