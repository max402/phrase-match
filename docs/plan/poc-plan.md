# PhraseMatch proof of concept

## 1. Goal and exit criteria

Prove that a writer can open PhraseMatch from another macOS editor, enter a Russian idiom, and see useful German and English equivalents while staying in their writing flow. Explanations use English in this slice. The macOS app is the first PoC client. The web-first product direction shapes the HTTP contract now and gets a small browser lookup client after the macOS lookup, history, and editing flows work.

- On Maxim's Mac, build, test, and launch the app using SwiftPM and Command Line Tools. In TextEdit and a second editor, use the same shortcut to open and focus the popup. Escape dismisses it. Verify the shortcut without granting Accessibility or Input Monitoring access and check the menu-bar fallback.
- Both reference lookups produce ranked German and English variants, target-language examples, register and usage notes, and appropriate origin treatment. The first card distinguishes stricter control from softer and neutral alternatives and includes an opposite in its usage notes. The second distinguishes prying from disclosing and warns about “air one's dirty laundry.”
- A lookup that misses the seed data shows a useful streamed preview, then a completed card. The next lookup reuses the saved card without invoking the provider. Unsupported input and backend failures are understandable and retryable when appropriate.
- Browse completed lookups, open an earlier card, and save a correction. The correction survives app and backend restarts and appears on the next lookup. A stale save preserves the current stored revision and the user's draft.
- On the warmed local stack, the client-observed p95 time to first useful result is at most 1,000 ms for both stored hits and deterministic fake misses, measured separately. See [§6](#6-latency-and-failure-handling) for the protocol.
- The browser client consumes the same SSE contract. The automated offline suite passes with PostgreSQL and the fake provider after toolchain dependencies and Docker images are available. Record results for the GUI and automated acceptance separately.

The offline PoC proves the interaction, reuse, and persistence paths. Arbitrary-phrase language quality, draft latency, and cost are separate outcomes of the approved review-only draft path ([§11](#11-owner-draft-path) and [D1](decisions-for-maxim.md#d1-live-model-input-privacy-and-spend)).

## 2. System and components

```mermaid
flowchart LR
    M["macOS menu-bar app<br/>hotkey, lookup, history, corrections"]
    W["Browser lookup companion<br/>local same-origin proxy"]
    A["Spring Boot / Kotlin<br/>HTTP and semantic SSE"]
    K["Lookup orchestration<br/>validation and cache-first resolution"]
    D[("PostgreSQL<br/>card documents and lookup history")]
    P["Provider adapter<br/>deterministic fake by default"]
    Q["Owner draft entry point<br/>explicit draft command, private review queue"]
    L["Flash Next draft model<br/>Mac Studio LAN runtime"]
    M -->|"loopback HTTP / SSE"| A
    W -->|"loopback HTTP / SSE"| A
    A --> K
    A -->|"history and revisioned edits"| D
    K -->|"read stored card first; commit card + history"| D
    K -->|"miss only"| P
    Q -->|"one explicit request, one attempt"| L
    L -.->|"draft for Maxim's review"| Q
```

| Component | Choice and rationale |
|---|---|
| macOS app | SwiftPM (Swift 6, minimum macOS 14), SwiftUI views hosted by AppKit. Use a single focusable `NSPanel` and an `NSStatusItem`; register one system-wide shortcut through HIToolbox's `RegisterEventHotKey`. Isolate registration behind a small interface and exercise it on Maxim's Mac. Default shortcut is ⌃⌥⇧P. A shell script assembles a local `.app` from the SwiftPM product using an `LSUIElement` plist. Use `URLSession.bytes(for:delegate:)` for the POST response stream. [Apple URLSession documentation](https://developer.apple.com/documentation/foundation/urlsession) |
| Backend | JDK 21, Spring Boot 4.0.x and Kotlin, one Gradle project with packages for domain, storage, providers, lookup, and HTTP. Use a pinned Gradle 8.14.x wrapper and a matching pinned Kotlin version. Spring MVC with an explicit bounded async executor is sufficient for a loopback SSE service. [Spring Boot 4.0 system requirements](https://docs.spring.io/spring-boot/4.0/system-requirements.html) |
| Storage | PostgreSQL 18 in Docker Compose, Flyway migrations, Spring JDBC and short transactions. Use indexed canonical keys, JSONB card content, and relational IDs, revisions, and history. Exercise SQL on real PostgreSQL in tests. |
| Provider | A backend-only Kotlin port that takes normalized request context and emits a structured preview (optional), then final content or a typed failure. A deterministic, network-free fixture adapter implements it. Provider-specific formats, configuration, and credentials stay within the adapter. |
| Draft path | Review-only owner drafting per the 2026-12-13 D1 approval, separate from the lookup provider: an explicit owner request makes one non-streaming attempt against the configured Mac Studio LAN runtime, and the result waits in a private review queue for Maxim. The adapter is #40; the planned local `draft` command and queue are #90. Lookup misses never invoke the model. See [§11](#11-owner-draft-path). |
| Browser companion | Plain HTML/JS and a dependency-free Node 24 loopback server that forwards the single lookup route and flushes SSE chunks as they arrive. Proves real browser consumption of the public contract and gives the subsequent web client a reference path. |

Use one local workspace per backend/database. Both services bind to `127.0.0.1` by default, with no cross-origin access. Require the service's own loopback Host and port. Accept requests without an Origin from native clients and the proxy. Otherwise require the service's own origin. The browser proxy checks the browser's Origin before forwarding the lookup route, builds the upstream Host from its configured backend URL, and leaves the browser Origin off the upstream request. The desktop app does not read other apps' text, capture keystrokes, alter the clipboard, or submit while typing. The user enters text and presses Return or clicks Look up. Shared hosting, identity, and tenant isolation are release gates beyond this local design.

## 3. Card data model

The stored key is `(source_language, normalized_phrase)`. PoC v1 handles one source language (`ru`), one inferred sense, and always returns both targets in order `de, en`. No substring or cross-sense matching. Normalize by Unicode NFC, trimming and collapsing Unicode whitespace (including NBSP), and lowercasing with `Locale.ROOT`. Preserve punctuation, accents and distinctions such as Russian е/ё. Keep the display form in the card and the submitted spelling in history.

- `card_documents` stores a UUID, unique key, `content jsonb`, positive revision, origin (`seed` or `generated`), nullable provider/model/prompt version, and `updated_at` (UTC). Revision starts at 1. Provider provenance is populated together for generated cards.
- `lookup_history` stores an increasing bigint ID, card UUID FK with cascade on delete, submitted phrase, and UTC lookup time. Every successful submission creates one entry, including repeats. Entries link to the current card. Their query text and time stay as submitted.
- `Card` on the wire wraps the document as `{id, revision, updatedAt, provenance, content}`. IDs are UUID strings; times are RFC 3339 UTC. Provenance is `{origin:"seed"}` or `{origin:"generated", provider, model, promptVersion}`. User saves increment revision and retain provenance and the source. User edits never replace the immutable seed fixtures and never enter a provider request.
- `CardContent` below applies to provider final output, persisted content and PUT bodies. Variant list position is rank. `register` is a short human-readable label. `closenessNote` explains semantic fit or trade-offs. Examples use the target language. Notes and warnings are arrays so absence is explicit. Origin status distinguishes imagery from unknown history. Treat the thumbscrew and machine-nut comparison as imagery; avoid asserting an undocumented historical derivation. An opposite may be included in `usageNotes`.

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "type": "object",
  "additionalProperties": false,
  "required": ["source", "meaning", "targets", "usageNotes", "origin"],
  "properties": {
    "source": {
      "type": "object",
      "additionalProperties": false,
      "required": ["phrase", "language"],
      "properties": {
        "phrase": {"type": "string", "minLength": 1, "maxLength": 160},
        "language": {"const": "ru"}
      }
    },
    "meaning": {"$ref": "#/$defs/note"},
    "targets": {
      "type": "array",
      "minItems": 2,
      "prefixItems": [
        {"allOf": [{"$ref": "#/$defs/target"}, {"properties": {"language": {"const": "de"}}}]},
        {"allOf": [{"$ref": "#/$defs/target"}, {"properties": {"language": {"const": "en"}}}]}
      ],
      "items": false
    },
    "usageNotes": {"type": "array", "maxItems": 4, "items": {"$ref": "#/$defs/note"}},
    "origin": {
      "type": "object",
      "additionalProperties": false,
      "required": ["status", "note"],
      "properties": {
        "status": {"enum": ["imagery", "unknown"]},
        "note": {"$ref": "#/$defs/note"}
      }
    }
  },
  "$defs": {
    "phrase": {"type": "string", "minLength": 1, "maxLength": 160},
    "note": {"type": "string", "minLength": 1, "maxLength": 400},
    "variant": {
      "type": "object",
      "additionalProperties": false,
      "required": ["phrase", "register", "closenessNote", "example"],
      "properties": {
        "phrase": {"$ref": "#/$defs/phrase"},
        "register": {"type": "string", "minLength": 1, "maxLength": 60},
        "closenessNote": {"$ref": "#/$defs/note"},
        "example": {"$ref": "#/$defs/note"}
      }
    },
    "target": {
      "type": "object",
      "additionalProperties": false,
      "required": ["language", "variants", "warnings"],
      "properties": {
        "language": {"enum": ["de", "en"]},
        "variants": {
          "type": "array", "minItems": 1, "maxItems": 3, "items": {"$ref": "#/$defs/variant"}
        },
        "warnings": {
          "type": "array",
          "maxItems": 3,
          "items": {
            "type": "object",
            "additionalProperties": false,
            "required": ["phrase", "note"],
            "properties": {
              "phrase": {"$ref": "#/$defs/phrase"},
              "note": {"$ref": "#/$defs/note"}
            }
          }
        }
      }
    }
  }
}
```

Additional invariants apply beyond structural validation. Reject whitespace-only text and control characters in single-line fields. Check normalized source equality on generated output. Edits must carry the current card's source verbatim. Reject duplicate normalized phrases within each target's variants and any warning whose normalized phrase duplicates a ranked variant for that target. The schema checks shape and language labels. Human review checks idiomatic accuracy and historical claims.

## 4. API and event contract

API paths start at `/api/v1`, with liveness at `/health`. The backend base URL defaults to `http://127.0.0.1:8080`. Use UTF-8 JSON and camelCase fields. Reject unknown request properties and cap request bodies at 32 KiB before decoding.

| Method and path | Request and result |
|---|---|
| `GET /health` | `200 {"status":"ok"}`. Local liveness independent of a provider call. |
| `POST /lookups` | JSON `{phrase, sourceLanguage:"ru", targetLanguages:["de","en"]}`. Target order is fixed in requests and responses. Returns `200 text/event-stream` for a valid request, with no-cache headers. Reject wrong type, empty input, input above 160 Unicode characters, or invalid language selection before starting the stream. |
| `GET /cards/{id}` | `200` with `Card` and `ETag: "<revision>"`, or `404`. |
| `PUT /cards/{id}` | Complete `CardContent` and exact strong `If-Match: "<revision>"`. Returns updated `Card` and ETag. Return `428` for absent precondition, `400` for malformed precondition or invalid content, `404` for a missing ID, `412` for stale revision. Re-read the current card on conflict. |
| `GET /history?limit=20&before=<id>` | `200` with `{items, nextBefore}`. Items contain `{id,cardId,phrase,sourceLanguage,lookedUpAt}`; IDs and `nextBefore` are decimal strings, so JavaScript can preserve bigint precision. Sort ID descending, apply an exclusive `before`, and return `nextBefore:null` at the end. Default limit 20, range 1–100. |

Before stream start, errors use the JSON envelope `{code,message,retryable}`. Codes are `invalid_request` (400), `forbidden_origin` (403), `not_found` (404), `stale_revision` (412), `payload_too_large` (413), `unsupported_media_type` (415), `precondition_required` (428), and `busy` or `storage_failure` (503). A stale revision can be resolved by reloading and explicitly saving again. Never include SQL, stack traces, or provider responses in user-facing messages.

### SSE

Each event is `event: <name>` and `data: <one UTF-8 JSON object>`, followed by a blank line. Flush each frame. Clients support LF and CRLF, arbitrary byte chunking, and SSE comments. A frame's name and data shape agree with the shared contract fixtures.

| Event | JSON data | Client behavior |
|---|---|---|
| `accepted` | `{requestId}` (UUID) | Show lookup in progress. First frame of a started stream. |
| `preview` | `{meaning, language, variant}` with the same field types as §3 | Render the interpreted meaning and one ranked target variant with its example. At most once, on a miss. Label as provisional. |
| `complete` | `{card, servedFrom}` where `servedFrom` is `stored` or `generated` | Replace preview with persisted card and enable editing. Terminal. Stored hits can go directly from accepted to complete. |
| `lookup_error` | `{code,message,retryable}` | Clear the provisional display and present the error. Terminal. |

Stream errors use `unsupported_phrase` and `invalid_provider_output` (non-retryable), and `lookup_in_progress`, `busy`, `provider_timeout`, `provider_unavailable`, `storage_failure` (retryable). Use exactly one terminal event on an open stream. Unknown event names may be ignored for forward compatibility. Broken transport or EOF before terminal is an interrupted lookup. The clients cancel superseded or dismissed lookups, ignore stale events, and allow explicit resubmission. No automatic replay. If the server continues after disconnect and commits, the completed lookup is visible in history. If a failed send aborts the request before persistence, there is no history entry. Neither outcome may leave a partially saved card or a held slot.

## 5. Lookup, persistence, and correction

1. Validate the submitted request and derive the canonical key. Check PostgreSQL before acquiring a generation slot. On hit, record history and return the stored card.
2. On miss, reserve the key within the single backend process. A simultaneous miss for the same key gets `lookup_in_progress`. Limit generation to two distinct keys. Recheck storage after acquiring the slot and release all slots on every exit path.
3. Use the fake provider by default. It returns curated deterministic content for a known unseeded fixture, publishes a valid preview before completion, and reports unsupported input for other misses. Test-only doubles exercise typed failures, timeouts, malformed content, and gated release. The live model is not on this path: it sits behind the separate owner draft entry point ([§11](#11-owner-draft-path)), where one explicit request makes one attempt and the result reaches lookups only after Maxim's review and publication.
4. Validate final content. Persist a generated card and its history entry in one transaction. Use an insert that preserves any existing card on canonical-key conflict, then return the winning record. A failed or invalid generation leaves no card or history. External work takes place outside database transactions.
5. Saving a correction uses a compare-and-set on revision. For this single-user workspace the correction becomes the stored result for that key. The macOS editor exposes meaning, existing variant text, notes, warnings, and origin fields. Source and target language structure stay fixed. A stale edit keeps the draft intact and lets the user reload the latest revision and retry deliberately.

## 6. Latency and failure handling

- **Measure useful content.** The first useful result is a parsed preview containing meaning, a target variant and example, or a complete stored card. Measure from explicit submit. Ignore header arrival and `accepted` for this metric. The app records elapsed time to its first visible useful state without logging content. The local harness measures from HTTP submission to parsing that same event.
- **Keep stored lookups short.** Warm the process and pool, use an indexed key lookup and a short history write, and flush the complete frame immediately. Budget ≤250 ms for the local backend path on hits, with the balance of the 1,000 ms allocated to client handling and scheduling. Stored hits bypass provider and embedding calls.
- **Bound cold work.** Flush the first valid preview as soon as available. Limit provider work to six seconds elapsed and the stream to ten seconds on the server. Give the client twelve seconds for the request. Start with four bounded MVC streaming workers and a short queue of eight, with two generation slots. Refuse overload rather than accumulate unbounded work. The draft path is outside this gate: its metric is time to final draft, measured per attempt from the explicit request to reviewable output. The 2026-12-13 reasoning trial reached a 42-second median, and every attempt is bounded by the ten-minute deadline in [§11](#11-owner-draft-path).
- **Reproduce the number.** Run 5 warm-up submissions followed by 30 serial measured submissions per cohort on the same warmed Mac stack. Use fixture hits for the stored cohort. For fake misses, remove only the designated generated fixture card and its linked history between trials, outside the timed interval, in a disposable acceptance database. Assert expected `servedFrom` and event order on each trial. Report nearest-rank p50 and p95 for first useful content and completion, plus counts and errors. The offline gate fails on errors or first-useful p95 above 1,000 ms in either cohort. Record separate GUI spot checks with the app timer and separate live measurements if enabled.

## 7. Repository layout and commands

Run commands from the repository root unless a subshell changes directory. Port overrides are for disposable smoke instances and local development.

| Path | Ownership and entry point |
|---|---|
| `backend/` | Gradle wrapper, Spring app, Flyway. `(cd backend && ./gradlew test bootJar)` |
| `macos/` | SwiftPM targets `PhraseMatchApp` and `PhraseMatchCore`, tests and bundle script. `swift build --package-path macos`, `swift test --package-path macos`, `./macos/scripts/build-app.sh` |
| `contract/` | JSON Schemas, event examples, and curated fixtures. `npm ci --prefix contract`, then `npm --prefix contract test` |
| `web/` | Local browser companion. `node --test web/*.test.mjs`, `node web/server.mjs` |
| `compose.yaml` | PostgreSQL on loopback port 55432. `docker compose up -d --wait db`. Then `(cd backend && ./gradlew bootRun)`. |
| `scripts/` | Disposable acceptance stack and diagnostics. `./scripts/poc-smoke.sh`. |
| `docs/plan/`, `docs/backlog/` | Architecture and worker task specs. |

Backend overrides are `PHRASEMATCH_PORT` and `PHRASEMATCH_DB_URL` (JDBC URL). Compose supports `PHRASEMATCH_DB_PORT`. The app and browser server accept a loopback `PHRASEMATCH_BASE_URL` override. The normal packaged app opens with `open macos/.build/PhraseMatch.app`. After dependencies are cached, offline tests need Docker for PostgreSQL and require no live inference credential.

## 8. Testing and reference cards

- Contract tests validate curated cards, positive and negative schema cases, and event fixtures. Keep language fixtures intentionally authored from the brief and synthetic examples. Both clients exercise the shared SSE examples.
- JVM tests exercise normalization and validation, deterministic generation, cache hits, concurrent misses, failure cleanup, endpoint framing, and validation before writing. Run migrations, atomic card/history writes, cursor ordering and stale revisions against PostgreSQL Testcontainers.
- Swift tests cover incremental UTF-8/SSE parsing, cancellation, stale-event isolation, lookup, history pagination and edits using fakes. A manual Mac test covers real focus, keyboard layout, handoff back to the editor, and the menu-bar fallback.
- Browser tests check incremental rendering state, proxy streaming with a mock backend and error recovery. Use the current desktop browser for a visual smoke check.
- End-to-end smoke launches the real backend and disposable PostgreSQL, checks fixture hits and cold/hot behavior, saves edits, restarts the backend against the same DB, checks history, and verifies that a stale edit does not replace the saved revision.

| Fixture | Required observations |
|---|---|
| Seed `Закручивание гаек` | Meaning is tightening control. German leads with `die Daumenschrauben anziehen`, then `die Zügel straffer ziehen` as softer, and `Verschärfung` as neutral. English leads with `to tighten the screws`, then crackdown wording and `to tighten the reins`. Contrast imagery and include the easing-control opposite in usage notes. |
| Seed `копаться в грязном белье` | German leads with `in fremder schmutziger Wäsche wühlen`, English with `dig into someone's dirty laundry`. Explain what airing one's dirty laundry actually means and why it fits a different situation. |
| Fake-only `делать из мухи слона` | Produces a validated German/English card on cold lookup, then a stored hit. Show German `aus einer Mücke einen Elefanten machen` and English `to make a mountain out of a molehill`, with examples and register. |

## 9. July architecture and PoC deviations

The July baseline comes from the read-only architecture, product, knowledge, delivery, lookup, and backend wiki pages. Maxim's December brief governs the PoC client order and direct corrections.

| July design | PoC choice and reason |
|---|---|
| Android-first KMP/Compose, Google Play closed test | SwiftPM macOS first to test the writer's OS shortcut. The reusable HTTP contract and browser companion prepare the web product. Android/iOS, KMP, and store delivery are deferred. |
| Spring Boot/Kotlin modular monolith, provider adapters, semantic SSE, stored lookup before generation | Retained. Fit the proven vertical slice into one local process. |
| PostgreSQL/pgvector with normalized expressions, senses, directed counterpart assertions, and jOOQ | Retain PostgreSQL, Flyway, stable IDs, ordered directed alternatives, and provider provenance. Store the JSONB card projection directly with JDBC and an exact key. Add the normalized KG, multi-sense handling, pgvector, and jOOQ after retrieval/evaluation justifies them. |
| Durable jobs with SSE reconnect | Stream a single bounded POST response. Persist only finished cards and history. The loopback PoC can retry explicitly; resumable jobs and event replay become relevant with remote/multi-instance operation. |
| Broader language and editorial/community launch scope | Russian → German and English together, one sense per lookup, direct local corrections. Defer reverse lookup, additional languages, auth, shared moderation, and the July seed/D90 scale. |
| OCI, HTTPS, delivery approvals and operational release gates | Run locally with Compose. OCI remains the proposed hosted pilot path after distribution, data, and access decisions. |

## 10. Risks

| Risk | Mitigation or evidence needed |
|---|---|
| Shortcut registration, conflict, or focus behaves differently on Maxim's Mac | Test early on the actual machine with two editors and keyboard layouts in use. Show a menu-bar fallback and report registration failure. Escalate only if the global shortcut gate fails. |
| Fake timings hide latency or weak equivalents from a real model | Report fake and live cohorts independently and review blind holdouts before claiming live readiness. Data and cost limits are the D1 limits approved on 2026-12-13, applied per attempt through the explicit owner draft entry point ([§11](#11-owner-draft-path)). |
| Exact normalization misses inflections and cannot disambiguate polysemy | Constrain the acceptance corpus, preserve display text, and keep source/sense/counterpart concepts available for later retrieval work. |
| Stale edits, duplicate misses, or stream interruption | Unique key, revision compare-and-set, bounded in-process reservations, transactional history, and explicit retry behavior. |
| Model output overstates origins or gives a literal translation | Require structured examples and warnings, keep uncertain origin language, and review cards with a fluent reader. |
| Private writing leaks into logs or an external provider | Bind services to loopback, redact content and credentials, default to the fake, and keep every live submission inside the explicit owner draft entry point and the approved D1 limits ([D1](decisions-for-maxim.md#d1-live-model-input-privacy-and-spend)). |

> **Coordinator note (2026-12-11, from T-010/T-012 reviews):** the PoC macOS UI uses AppKit views (panel, `RootView`, `ResultCardView`) so the app builds with Command Line Tools alone. SwiftUI property-wrapper macros need full Xcode and require Maxim's approval plus a plan update. T-013/T-014 build on the same AppKit result view.

> **Coordinator note (2026-12-11, from T-004 review):** canonical lookup-key normalization is NFC → collapse Unicode White_Space → trim → lowercase(ROOT) → NFC (the final NFC makes it idempotent). Timestamps are UTC with uppercase `Z` and 0–9 fractional digits. T-008/T-009 use `DomainJson` at the HTTP boundary.

## 11. Owner draft path

Maxim approved Flash Next with reasoning on his Mac Studio LAN runtime on 2026-12-13, and he reviews every draft personally ([D1](decisions-for-maxim.md#d1-live-model-input-privacy-and-spend)). Drafting is review-only and separate from lookups: a normal lookup miss keeps the deterministic fixture flow, and only an explicit owner draft request reaches the model.

- **Attempts and concurrency.** One explicit request makes one non-streaming attempt on the configured LAN runtime. One owner draft is active at a time; a second request while one is active is refused rather than queued. A model failure is terminal for that attempt, and a later explicit re-request is a new attempt.
- **Payload and limits.** The request carries the separately configured external system prompt plus exactly the submitted phrase, `sourceLanguage`, and `targetLanguages` of one owner-submitted `LookupRequest`. Every attempt requires the bearer key from `PHRASEMATCH_DRAFT_API_KEY` and is bounded by a cap of 16,000 completion tokens total, including reasoning and answer tokens, a ten-minute deadline, and 64 KiB request and 1 MiB response body limits. There is no aggregate usage cap.
- **Tracking.** The adapter is #40; the planned local `draft` command and its private review queue are #90. A draft becomes servable by lookups only after Maxim approves it and a separate catalog step publishes it.
- **Metric.** Time to final draft is measured per attempt from the explicit request to reviewable output. The 2026-12-13 reasoning trial produced 46 cards from 49 phrases with a 42-second median; these are trial results, not targets. The 1,000 ms offline latency gate in [§6](#6-latency-and-failure-handling) applies only to the two cohorts it measures there: stored hits on the seed fixtures and deterministic fake misses.
