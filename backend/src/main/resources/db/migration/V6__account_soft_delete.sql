-- GH-171: soft delete of an account — the start of its 30-day recovery window.
--
-- `deletion_requested_at` records the moment a confirmed `DELETE /api/v1/account`
-- asked for this account's deletion: NULL means the account is not awaiting
-- deletion, and a set value is the injected server clock's instant, truncated to
-- the microseconds `timestamptz` keeps, written in the same transaction that
-- revokes the account's sessions (every `anonymous_sessions` row of that
-- principal).
--
-- Nothing is removed by this migration or by the deletion itself: the account
-- row, its `lookup_history` rows, and its `principal_preferences` row all stay,
-- and the 30-day recovery window reads this column to tell an account that is
-- awaiting deletion from one that is not. Recovery and the purge after the
-- window are separate tickets.

ALTER TABLE google_accounts ADD COLUMN deletion_requested_at timestamptz NULL;