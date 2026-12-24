# MVP account deletion (GH-171)

Status: implemented. Scope: the signed-in writer's own deletion request — one
route that records the request and revokes the account's sessions, starting a
30-day recovery window.

Owner decision, 2026-12-24 (question Q1, answer C): **soft delete with a
30-day recovery window**. This document and the implementation cover only the
deletion request and the session revocation. Recovery inside the window, and
the purge after it, are separate tickets; nothing in this route removes or
anonymises data.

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
recoverable until 30 days after that instant, and the recovery flow and the
purge that follows the window are the separate tickets that read this column.
Within this ticket the window only has to be *openable and visible*: the
account's `google_accounts` row, its `lookup_history` rows, and its
`principal_preferences` row all still exist after the delete — no data is
removed, hidden, or anonymised here.