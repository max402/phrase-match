# MVP lookup job contract (proposed `api/v2`)

Status: proposed contract, settled by this document for implementation. Scope: the durable
lookup job lifecycle — submit, status, and replay — so that job execution and SSE subscriptions
agree about retries and ownership.

Out of scope, like the ticket: schema migration, runtime code, changing v1 cancellation, and
publishing production routes. Nothing here changes the running `api/v1` request-tied stream; v1
stays the contract the current mobile and browser clients use.

## 1. Versioned route strategy and settled defaults

**Versioning (approved 2026-12-20, owner defaults).** `api/v1` keeps its current frozen shape
(poc-plan §4): `POST /api/v1/lookups` ties one FutureTask to one emitter and one connection, and
no v1 route changes. The durable contract is added beside it under `/api/v2/lookup-jobs`. v2 is
additive: same JSON style (UTF-8, camelCase, unknown request properties rejected, 32 KiB body
cap), same error envelope `{code,message,retryable}`, and the v1 event names keep their meaning
where the meanings match. A client may use either version against the same backend and the same
canonical lookup key, so a v2 job's stored card answers a v1 lookup of the same phrase and vice
versa.

**Settled defaults from the ticket's open questions (owner answered 2026-12-20):**

1. The versioned route strategy above is approved.
2. Job ownership for local anonymous callers: the anonymous caller that submits a job owns it,
   proven by a per-job capability token the server issues at submit (§3). No accounts are needed.
3. Replay data is retained for 24 hours after the job's terminal event (§6).
4. A provider call with an unknown outcome after worker death terminally fails the job with an
   explicit resubmission error. Recovery does not require a provider that contractually
   deduplicates calls (§7).

## 2. Routes

| Method and path | Result |
|---|---|
| `POST /api/v2/lookup-jobs` | `201` a new job, `200` an idempotent replay of an existing job, or a pre-stream error (§3). |
| `GET /api/v2/lookup-jobs/{jobId}` | `200` the job's current status document, or `401`/`403`/`410` (§4). |
| `GET /api/v2/lookup-jobs/{jobId}/events` | `200 text/event-stream` the events after the cursor, then live tail, or `400`/`401`/`403`/`410` before the body (§5). |

All paths sit under `/api/v2`, served by the same loopback backend. Job IDs and event IDs are
decimal or UUID strings that a JSON client can keep intact: `jobId` is a UUID; event IDs are
decimal strings in the SSE `id:` field, never JSON numbers.

## 3. Submit — `POST /api/v2/lookup-jobs`

Request body, identical to the v1 lookup request:

```json
{ "phrase": "делать из мухи слона", "sourceLanguage": "ru", "targetLanguages": ["de", "en"] }
```

Target order is fixed in requests and responses, as in v1. Validation errors are the v1 set
(wrong type, empty input, more than 160 Unicode code points, invalid language selection) using
v1's pre-stream codes.

Required header: `Idempotency-Key`, a non-empty caller-chosen string of at most 200 characters
(UUIDv4 recommended, compared byte-exact). The key is a **caller secret**: it must be unguessable
and must not be derived from the phrase, because any caller that replays another caller's exact
key gets that job's document and its `ownerToken` (Statuses table below). Missing it is `400` with
`{"code":"missing_idempotency_key","message":"Idempotency-Key header is required.","retryable":false}`.

### Idempotency scope

The key is scoped to this route and version — `POST /api/v2/lookup-jobs` plus the exact key
string — and it lives as long as the job it created: from submit until that job is purged with
its replay data 24 hours after its terminal event (§6). Within that window the key always
resolves to the same job. After the purge the same string is a fresh key and creates a new job.
A resubmission after a terminal failure therefore uses a **new** key; the old key keeps pointing
at the failed job until the purge, so a blind retry of the original request replays the failure
instead of silently starting a second provider call.

### Equivalent-request comparison

The server stores a canonical digest of the accepted request with the job. Two requests are
equivalent when their canonical digests are equal. The digest compares, field by field:

- `phrase`, after the canonical lookup-key normalization from poc-plan (NFC → collapse Unicode
  White_Space → trim → lowercase(ROOT) → NFC);
- `sourceLanguage`, exact wire value;
- `targetLanguages`, exact wire values, order-sensitive.

Byte-level differences that survive parsing — whitespace, JSON member order — are equivalent
because the comparison is on parsed fields. Any other difference is **changed content**,
because unknown properties were already rejected at validation. Reordered target languages are
changed content: target order is part of the request.

### Statuses

| Situation | Status and body |
|---|---|
| New key. | `201`, `Location: /api/v2/lookup-jobs/{jobId}` (§4 shape, `status:"queued"`, plus `ownerToken`). |
| Known key, equivalent request. | `200`, the same job's current §4 document, plus the same `ownerToken`. No new job, no new provider call, no second history entry. |
| Known key, changed request. | `409` — AC2 example in §8. |
| Unknown key, but another job for the same canonical lookup key is `queued` or `running`. | `409 {"code":"lookup_in_progress","message":"A lookup job for this phrase is already running.","retryable":true,"jobId":"<active job id>"}` — only the active job's owner can follow it (its token is not in this body), so a caller told about someone else's job waits and resubmits with a new key; the stored card then answers it as a stored hit. |
| Invalid body or missing header. | `400`, §8 envelope. |
| Overload (queue full after admission). | `503 {"code":"busy",…,"retryable":true}`. |
| Storage failure at admission. | `503 {"code":"storage_failure",…,"retryable":true}`. |

## 4. Ownership and status — `GET /api/v2/lookup-jobs/{jobId}`

The `201`/`200` submit body carries `ownerToken`: an opaque random value of at least 128 bits
issued once per job and returned again on every idempotent replay. Status and replay requests
must send it as `Authorization: Bearer <ownerToken>`.

**One ordered check, shared by this status route and the replay route (§5).** Evaluate in this
order and stop at the first match; §6 and the §8 table state the same rule:

1. Missing `Authorization` → `401 {"code":"job_unauthorized","message":"Provide the job's owner token.","retryable":false}`.
2. The token does not match this job — a token from another job, a mistyped token, any token
   against an unknown ID, or a purged tombstone whose stored token does not match → `403`, the
   wrong-owner example in §8. A mismatch is `403` even when the job ID is unknown or purged, so
   the check never leaks existence to a stranger. This step does not fire when the presented
   token matches a live job or a purged tombstone.
3. The token matches and the job is purged → `410`, §6.
4. The token matches and the job is live → `200`.

Neither route ever answers `404` for a job ID: a mistyped UUID and a stranger's token look
exactly alike (`403`), and `410` is only reached after the caller has proved ownership.

Status document, `200`:

```json
{
  "jobId": "0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4",
  "status": "running",
  "attempt": 1,
  "createdAt": "2026-12-20T12:00:00Z",
  "updatedAt": "2026-12-20T12:00:04Z",
  "terminalAt": null,
  "result": null,
  "error": null
}
```

- `status` is `queued | running | completed | failed`. `completed` and `failed` are terminal.
- `attempt` counts worker claims (never more than 2, §7).
- When terminal: `result` is the §5 `complete` payload (`{"card":…,"servedFrom":…}`) for a
  `completed` job and `error` is the §5 `lookup_error` payload for a `failed` job; the other
  field stays `null`. `terminalAt` is the UTC time of the terminal event.
- Timestamps are canonical UTC (`Z`, no forced fractional digits), as in v1.

Non-`200` results are exactly the four steps above: `410`, §6, for a purged job whose token
matches, and `403` for a purged or unknown ID under any other token.

## 5. Replay — `GET /api/v2/lookup-jobs/{jobId}/events`

`200 text/event-stream`, `Cache-Control: no-cache`, frames exactly as v1 §4 (`event:` line, one
`data:` JSON object, blank line, flushed), plus the SSE `id:` line: every event frame carries
`id: <n>` with that event's number. Heartbeats are SSE comments (`:` lines) and carry no id.
Unknown event names may be ignored, as in v1.

**Ownership** uses §4's ordered check unchanged, and it runs first: missing token → `401`,
mismatched token → `403` even when the job ID is unknown or already purged, purged job with a
matching token → `410` (§6), matching token on a live job → `200`. This route never answers `404`
for a job ID. The `400` invalid-cursor error below is only reached after ownership passes.

**Sequence numbering.** Events are persisted before they are flushed. Each append assigns the
job's next number — decimal, starting at 1, no gaps — inside the same short transaction that
writes the event, so the log order and the number order always agree. Numbers are per job; they
restart at 1 for every job. A transport failure after a flush never unnumbers an event: it stays
in the log and replays later, possibly visibly twice to one caller across a reconnect.

**Cursor.** `Last-Event-ID: <n>`, decimal digits only, means "I have everything through n; send
n+1 onward". An absent header replays the whole log. The response first replays the stored
events after the cursor, then stays open as a live tail of events appended while connected;
replay and live delivery use the same frames and numbers. If the job is already terminal and the
cursor is at or past its terminal event, the body contains no events and closes. A cursor that
is not digits is `400 {"code":"invalid_event_cursor","message":"Last-Event-ID must be a decimal event number.","retryable":false}`
— a client that cannot parse its own cursor starts over with no header.

**Exactly one terminal frame** (`complete` or `lookup_error`) appears in the log of every job
that reached a decision, and nothing after it, as in v1. A stream that ends without a terminal
frame is the v1 interrupted-lookup case: reconnect, or read status.

### Public events and stage mapping

The epic's pipeline stages map onto exactly five event names. Each row is the stage's payload
contract; concrete frames appear in §9.

| Pipeline stage | Public event and payload |
|---|---|
| Admission | `accepted` — `{"jobId":"…"}`. First event of every started job. (v1's `requestId` becomes v2's `jobId`; the values are different identifiers for the same started lookup.) |
| Stored match | `progress` — `{"phase":"stored_match","attempt":1}`. Stored hit only. The outcome also shows in `complete.servedFrom:"stored"`. |
| Generation | `progress` — `{"phase":"generating","attempt":1}`. Generated hit only. |
| Validation | `progress` — `{"phase":"validating","attempt":1}`. Generated hit only. |
| Persistence | `progress` — `{"phase":"persisting","attempt":1}`. Generated hit only: the one transaction that commits the winning card, the job's history entry, and the terminal event (§7). On a stored hit the stage has no event: its only write, the history entry, commits in the stored-match transaction, and the card already exists. |
| Ranking | `progress` — `{"phase":"ranking","attempt":1}`. Generated hit only: orders the validated variants (at most three per target, matching the current v1 card schema in `contract/card-content.schema.json`) before the card projection. |
| Optional partial card | `preview` — `{"meaning":"…","language":"de","variant":{"phrase":"…","register":"…","closenessNote":"…","example":"…"}}`, the exact v1 preview shape. At most once, generated hit only, never before the job's `generating` event and never after the terminal event. The fields already satisfy the v1 §3 field rules, but the client still labels it provisional. |
| Completion | `complete` — `{"card":{"id":"…","revision":1,"updatedAt":"…","provenance":{"origin":"generated","provider":"…","model":"…","promptVersion":"…"},"content":{…}},"servedFrom":"generated"}`, the exact v1 complete payload. Terminal. |
| Typed failure | `lookup_error` — `{"code":"provider_timeout","message":"…","retryable":true}`. Terminal; the code set is §8. |

### Stage order by serving path

- **Stored hit:** admission → stored match (history entry commits here) → completion. Events:
  `accepted`, `progress stored_match`, `complete`. No generation, validation, ranking,
  persistence event, or preview.
- **Generated hit:** admission → generation → validation → ranking → persistence (card +
  history + terminal event in one transaction) → completion. Events: `accepted`, `progress
  generating`, optionally `preview`, `progress validating`, `progress ranking`, `progress
  persisting`, `complete`. The optional `preview` sits between `generating` and `validating` —
  it is the first valid interim interpretation, not a validated final card.
- **Failure:** the job's `lookup_error` is terminal wherever the stage that failed sits; stages
  after it never emit. A failure before any provider dispatch (for example admission slot
  exhaustion) fails after `accepted` with no other `progress` frames.

## 6. Retention and expired cursors

A job row and its complete event log live 24 hours past the terminal event; an abandoned
non-terminal job is driven terminal by the lease sweep (§7) and then follows the same clock.
The sweep purges the job row, the event log, and the idempotency key together, so replay can
never see a gap: the log is intact for the whole life of the job, and a cursor into purged
history means the job itself is gone. It keeps only a tombstone — the job ID and its owner token,
nothing else — for 24 hours after that purge, so the former owner can still prove ownership and
learn that its replay data is gone. Once even the tombstone is gone the ID is indistinguishable
from one that never existed: §4's ordered check answers `401` when the token is missing and
`403` for any presented token, because no stored token can match.

- Status and replay on a purged job whose token matches the tombstone → `410 {"code":"job_expired","message":"This job's replay data has been removed. Look up the phrase again.","retryable":false}`. On a purged job under any other token — or no token at all, for a caller who never owned it — §4's ordered check answers first: `403` (`401` when the header is missing). Existence is never leaked either way.
- The lookup result itself is not lost: the card (if the job completed) stays in the catalog and
  history. Recovery from `410` is a normal lookup — v1 or a new v2 job with a new key — which is
  cheap because the stored card answers it.
- A `Last-Event-ID` from a purged job is also `410` once the token matches; the client drops the
  cursor and starts fresh on its next lookup.

## 7. Claim, lease, and the crash matrix

A worker **claims** a job by moving it `queued → running` and incrementing `attempt` (at most 2
claims per job) while taking a time-bounded lease. Before dispatching to the provider the worker
persists a dispatch record in its own short transaction; after the provider call returns it
persists the outcome (validated output, or a typed failure) in its own transaction. The final
persistence transaction commits the card insert (winner-takes-all, preserving any card that
already won the canonical key), the job's history entry, the terminal event, and the terminal
job status together. A failed or invalid generation leaves no card and no history, as in v1.
External provider work happens outside database transactions.

The provider is called **at most once per claimed attempt**. A job is re-dispatched only if its
previous attempt recorded no dispatch; a new claim after a recorded dispatch never calls the
provider again. This is what makes the matrix below decidable from stored state alone.

| # | Crash point | What the database says | Recovery action | Provider calls permitted during recovery | Provider idempotency guarantee required? |
|---|---|---|---|---|---|
| 1 | Before claim | `queued`, `attempt` unchanged, no lease. | Lease sweep leaves it `queued`; the next worker claims it and proceeds normally. | 1 (that claim's single dispatch). | No. |
| 2 | Claimed, before provider dispatch | `running`, lease expired, `attempt` incremented, **no dispatch record**. | Sweep re-queues within the 2-claim budget (`running → queued`); the new claim finds no dispatch record and dispatches exactly once. If the budget is spent, the job fails with `{"code":"provider_uncertain","retryable":true}` even though no call was made — safer than risking two paid calls. | 1 if a claim remains, otherwise 0. | No. |
| 3 | Dispatch with unknown outcome | `running` (lease expired), **dispatch record present, no outcome**. | Cannot know whether the provider answered or billed. Sweep drives the job terminal: `failed` with `lookup_error {"code":"provider_uncertain","message":"The lookup provider's outcome is unknown. Resubmit the lookup with a new Idempotency-Key.","retryable":true}`. The client resubmits a new job with a new key. No automatic redispatch. | 0. | This is the one point where a provider that contractually deduplicates calls would be required — an automatic second dispatch is the only other option. MVP1 chooses terminal failure instead, so MVP1 requires **no** provider deduplication guarantee; the guarantee is a precondition for upgrading this row to automatic retry. |
| 4 | After validated output, before the database commit | Outcome record present and validated; job still `running` or `queued` again. | Sweep re-queues; the new claim reads the stored, already-validated outcome, skips admission through validation (no provider call), re-runs ranking and the persistence transaction, and commits. A card that another job meanwhile committed for the same canonical key wins the insert, and this job completes with that winning card — its terminal event records the winner and says `servedFrom:"stored"`. Recovery appends a `progress` event only when that phase is not already in the job's event log; it never appends a second `preview` or a second terminal frame. | 0. | No. |
| 5 | After the database commit | Job already `completed`/`failed` with its terminal event: the commit wrote card, history, terminal event, and status as one unit. | Nothing to repair. The worker may have died before acking; the sweep sees a terminal job and does nothing. Connected subscribers reconnect with their cursor and read the terminal frame from the log. | 0. | No. |

Exactly one history entry is written per job that completes (and per stored hit, via the
stored-match transaction), because history rides inside those transactions and recovery replays
transactions, not submits. A crashed attempt that never committed writes none.

## 8. Error envelope and the two named conflicts

Pre-stream and status errors use the v1 envelope `{code,message,retryable}` — never SQL, stack
traces, or provider responses in the message. On status and replay the host/Origin guard runs
before the §4 ownership check, which runs before the cursor and retention rules. Codes, with
their statuses:

| Code | Status | Retryable | Where |
|---|---|---|---|
| `invalid_request` | 400 | false | Body validation (§3), as v1. |
| `missing_idempotency_key` | 400 | false | Submit without the header. |
| `invalid_event_cursor` | 400 | false | `Last-Event-ID` that is not decimal. |
| `payload_too_large` | 413 | false | Body over 32 KiB, as v1. |
| `unsupported_media_type` | 415 | false | Non-JSON submit, as v1. |
| `lookup_in_progress` | 409 | true | Submit for a key that already has an active job; body gains one extra member, `jobId`, naming the active job. |
| `idempotency_conflict` | 409 | false | Key reuse with a changed request. |
| `forbidden_origin` | 403 | false | Host or Origin refused by the existing loopback guard, as v1. Runs before the owner-token checks. |
| `job_unauthorized` | 401 | false | Missing owner token on status or replay; first access check after the guard (§4). |
| `job_forbidden` | 403 | false | Owner token that does not match this job — a token from another job, a mistyped token, any token against an unknown ID, or a token that does not match a purged tombstone. The only answer for those cases, so the routes leak no existence and never use `404`. A matching token on a purged job is `job_expired` (`410`). |
| `job_expired` | 410 | false | Purged job whose owner token matched (§6). |
| `busy` | 503 | true | Overload, as v1. |
| `storage_failure` | 503 | true | Storage failure, as v1. |

Terminal-event codes are the v1 stream codes — `unsupported_phrase` and `invalid_provider_output`
(non-retryable), `busy`, `provider_timeout`, `provider_unavailable`, `storage_failure`
(retryable) — plus the new `provider_uncertain` (retryable, §7 row 3). `lookup_in_progress` no
longer appears as a stream code: two submissions for one phrase resolve at submit against the
durable store, not at a mid-stream collision.

The two conflicts the contract must state exactly:

**Wrong-owner access** — a caller uses job `0f6c1c2b-…`'s URL with a token issued for another
job (or with no token at all → `401` instead). The same body answers a mistyped job ID, any
token against an unknown ID, and a mismatched token against a purged ID, because those cases
are indistinguishable by design (§4). A matching owner token on a purged job is `410`, not this
body (§6):

```json
{ "code": "job_forbidden", "message": "This caller does not own the job.", "retryable": false }
```

**Key reuse with a changed request** — the same `Idempotency-Key` submitted with a different
canonical request:

```json
{ "code": "idempotency_conflict", "message": "This Idempotency-Key was already used for a different lookup request.", "retryable": false }
```

Neither body changes the job, starts work, or consumes a provider budget.

## 9. Transcripts

All four transcripts use `POST /api/v2/lookup-jobs` with
`Idempotency-Key: 5c0e7c8c-1f19-4a02-9e0b-2b3c65d1e0f0`,
`{"phrase":"делать из мухи слона","sourceLanguage":"ru","targetLanguages":["de","en"]}`, and
job `0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4`. Card contents are shortened; field names are exact.

### Stored hit

```http
POST /api/v2/lookup-jobs HTTP/1.1        →  201 Created
Location: /api/v2/lookup-jobs/0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4
Content-Type: application/json

{"jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4","ownerToken":"b1af4d…","status":"queued",
 "createdAt":"2026-12-20T12:00:00Z"}
```

```http
GET /api/v2/lookup-jobs/0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4/events HTTP/1.1  →  200 text/event-stream
Authorization: Bearer b1af4d…
Accept: text/event-stream

id: 1
event: accepted
data: {"jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"}

id: 2
event: progress
data: {"phase":"stored_match","attempt":1}

id: 3
event: complete
data: {"card":{"id":"2d9e…","revision":3,"updatedAt":"2026-12-19T09:14:02Z","provenance":{"origin":"seed"},"content":{"meaning":"to exaggerate enormously","targets":[{"language":"de","variants":[{"phrase":"aus einer Mücke einen Elefanten machen","register":"neutral","closenessNote":"same image and sense","example":"…"}]},{"language":"en","variants":[{"phrase":"to make a mountain out of a molehill","register":"neutral","closenessNote":"same sense","example":"…"}]}]}},"servedFrom":"stored"}
```

Three events: admission, stored match, completion — §5's stored-hit order. The worker's
stored-match transaction wrote this job's history entry.

### Generated hit

```http
GET /api/v2/lookup-jobs/0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4/events HTTP/1.1  →  200 text/event-stream
Authorization: Bearer b1af4d…
Accept: text/event-stream
```

```
id: 1
event: accepted
data: {"jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"}

id: 2
event: progress
data: {"phase":"generating","attempt":1}

id: 3
event: preview
data: {"meaning":"to exaggerate enormously","language":"de",
  "variant":{"phrase":"aus einer Mücke einen Elefanten machen","register":"neutral",
  "closenessNote":"same image and sense","example":"Aus einer Mücke macht man einen Elefanten."}}

id: 4
event: progress
data: {"phase":"validating","attempt":1}

id: 5
event: progress
data: {"phase":"ranking","attempt":1}

id: 6
event: progress
data: {"phase":"persisting","attempt":1}

id: 7
event: complete
data: {"card":{"id":"2d9e…","revision":1,"updatedAt":"2026-12-20T12:00:06Z",
  "provenance":{"origin":"generated","provider":"…","model":"…","promptVersion":"…"},
  "content":{…}},"servedFrom":"generated"}
```

The persistence transaction committed card, history, frame 7, and `completed` together; a `GET`
status now returns `status:"completed"` with `result` equal to frame 7's data.

### Failure

```
id: 1
event: accepted
data: {"jobId":"0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4"}

id: 2
event: progress
data: {"phase":"generating","attempt":1}

id: 3
event: lookup_error
data: {"code":"provider_timeout","message":"The lookup provider did not answer in time.","retryable":true}
```

The job is `failed` with `retryable:true`, so the client may resubmit — **with a new
Idempotency-Key**, because the old key still resolves to this failed job until the purge (§3).
No card and no history entry exist.

### Reconnect with a cursor

Owner A is streaming the generated-hit transcript above and disconnects after receiving event 3
(the `preview`). A reconnects mid-generation:

```http
GET /api/v2/lookup-jobs/0f6c1c2b-9ad1-4a3e-8b42-6d1f0c2e7aa4/events HTTP/1.1
Authorization: Bearer b1af4d…
Last-Event-ID: 3
Accept: text/event-stream
```

This request is a resume of that same submit: the path names owner A's job, the token proves
ownership of it, and the cursor `3` says everything through the preview was already seen. The
server replays from the log:

```
id: 4
event: progress
data: {"phase":"validating","attempt":1}

id: 5
event: progress
data: {"phase":"ranking","attempt":1}

id: 6
event: progress
data: {"phase":"persisting","attempt":1}

id: 7
event: complete
data: {"card":{…},"servedFrom":"generated"}
```

- **The request:** owner A's `GET …/events` on job `0f6c1c2b-…` with `Last-Event-ID: 3`.
- **First replayed frame:** the `id: 4` `progress validating` frame — exactly one past the
  cursor, matching the ticket's example (disconnect after event 3 → first replayed event is 4).
- **Terminal frame:** the `id: 7` `complete` frame, the same frame A would have seen online; the
  stream closes after it because it is the log's one terminal event.

Frames 4–7 are byte-identical to their live forms; replay never renumbers, reorders, or re-runs
anything — no provider call happens on reconnect.

## 10. Pointers

- v1 stream contract this version adds to: poc-plan §4–§5 (`docs/plan/poc-plan.md`).
- The deferred durable-job note this contract answers: poc-plan §9
  (`docs/plan/poc-plan.md`), the "Durable jobs with SSE reconnect" row.
