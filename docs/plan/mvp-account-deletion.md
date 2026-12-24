# MVP account deletion (GH-171)

Status: implemented. Scope: the signed-in writer's own deletion request — one
route that records the request and revokes the account's sessions, starting a
30-day recovery window — and the recovery of an account inside that window
(GH-290, §4).

Owner decision, 2026-12-24 (question Q1, answer C): **soft delete with a
30-day recovery window**, restored automatically but only after the user's
confirmation, with comment author names left as they are for 30 days. The
deletion request and the session revocation are GH-171; the two-step restore
is GH-290 (§4); the purge after the window is a separate ticket (#291).
Nothing in any of these routes removes or anonymises data.

## 1. Route

`DELETE /api/v1/account`, behind the same `ApiRequestGuard` (loopback
authority, origin, and pre-decode body cap) as the rest of the API tree. One
API version: the route sits under the existing `/api/v1` tree; no new version
is introduced.

Authentication is the standard session convention: `Authorization: Bearer
<credential>`, the credential resolved exactly as the session routes resolve
it. The caller must hold a current **account** session — a principal that
`google_accounts` carries. A principal is an account when `google_accounts`
carries its id; sessions of every kind are rows of `anonymous_sessions`.

Request body, the confirmation, and nothing else:

```json
{ "confirm": "DELETE" }
```

Unknown properties, a renamed property, a missing one, and a null are refused
by the same strict wire rules the other authenticated routes use.

| Result | Condition |
|---|---|
| `204` | The deletion is recorded and every session of the account is revoked. No body. |
| `401` `unauthorized` | No credential, an unknown or expired one, or a session whose principal is not an account (an anonymous installation). One envelope for all of them, so a refused caller cannot tell which failure it hit. The account check runs before the body is read, so a non-account session with a missing or wrong confirm is this 401 as well. Nothing changes. |
| `400` `invalid_request` | The caller holds an account session, and the body is missing or `confirm` is not exactly `"DELETE"` (for example `{"confirm":"yes"}`). Nothing changes; the caller's sessions still work. |
| `503` `storage_failure` | The transaction failed; nothing was committed and the request can be retried. |

## 2. What a confirmed delete does

One database transaction, in this order:

1. `google_accounts.deletion_requested_at` (added by
   `V6__account_soft_delete.sql`, nullable, `NULL` meaning "not awaiting
   deletion") is set to the injected server clock's instant, truncated to the
   microseconds `timestamptz` keeps.
2. Every `anonymous_sessions` row of that principal is deleted, live or
   already expired. After the delete, no credential of the account resolves —
   each one answers `401` on the session routes — while another account's
   sessions are untouched.

The two statements are scoped to the one principal. If `google_accounts`
carries no row for the principal — the anonymous case — nothing is written and
nothing is revoked, and the route answers `401`.

## 3. The 30-day recovery window

`deletion_requested_at` starts the account's 30-day window: the account is
recoverable until 30 days after that instant. The recovery flow that reads
the column is §4; the purge that follows the window is #291. Nothing in the
deletion or the recovery removes, hides, or anonymises data: the account's
`google_accounts` row, its `lookup_history` rows, and its
`principal_preferences` row all exist for the whole window.

## 4. Recovery: the two-step restore flow (GH-290)

Restore is automatic but never behind the user's back: it takes a fresh,
confirmed Google sign-in, and nothing is restored until the user confirms the
offer. The flow is two steps over the existing exchange routes.

**Step one — the offer.** `POST /api/v2/sessions/google` (request unchanged:
`Authorization: Bearer <installation credential>`, body `{"idToken":"…"}`,
the same nonce rules as any sign-in) to an account whose
`deletion_requested_at` is set and whose window is still open answers

```json
{ "code": "account_deletion_pending",
  "message": "this account is scheduled for deletion; confirm to restore it",
  "retryable": false }
```

with HTTP 409 and **nothing written**: the refusal throws inside the
exchange's transaction, so the account's row, its display profile, and the
consumed nonce all roll back — the nonce stays spendable, and the same ID
token can be sent again. This is the restore offer; a client shows the user
the confirmation dialog here.

**Step two — the confirmation.** After the user confirms, the client sends
the *same* request — same headers, same body, same validation — to
`POST /api/v2/sessions/google/restore`. Inside the window this answers
`201 {"principalId", "credential", "expiresAt"}` exactly like a normal
sign-in, with the account's **original** `principalId`, and sets
`deletion_requested_at` to NULL in the same transaction that issues the
session. The account's history and preferences — untouched by the delete —
are readable with the new credential. The route is a second route, not an
optional request field, because the wire rules refuse unknown properties;
it shares one handler with the sign-in route.

**The boundary.** The window is `GoogleAccountExchange.RECOVERY_WINDOW` —
30 days from `deletion_requested_at` — and it closes *at* the boundary: with
`deletion_requested_at` at or before `now - 30 days` (judged against the
server clock, at the microsecond `timestamptz` keeps), both routes answer
the ordinary `401 unauthorized` and write nothing; one microsecond inside
the window, `/google` still answers the 409 offer and `/restore` still
answers 201. A request whose nonce was not issued to the calling session, or
a request with no Bearer credential, is the 401 the exchange routes already
use, and leaves `deletion_requested_at` unchanged.

**What recovery does not change.** `/restore` on an account that is *not*
awaiting deletion (`deletion_requested_at` NULL) is the normal sign-in:
201 with its `principalId`. Comment author names are untouched by the whole
flow: they stay as they are while the `google_accounts` row exists, which
the 30-day window guarantees. Restoring requires a fresh Google sign-in —
there is no administrator restore, and the `DELETE /api/v1/account` route
itself is unchanged by recovery.