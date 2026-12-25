-- #154: the durable generation-quota ledger — quota policies and their
-- per-window reservations (docs/plan/mvp-lookup-job-contract.md, part of #3).
--
-- PoC admission is process-local; this ledger makes the allowance durable so
-- that one job uses at most one reservation across reconnects and retries. A
-- reservation is charged when a job is admitted, before the provider call, and
-- nothing here releases it: the approved settlement rule is that a timed-out
-- call keeps its charge (the provider call was made and may have been billed),
-- while a refused (Exhausted) call writes no row and consumes nothing.
--
-- generation_quota_policies is the quota policy as data, so a test policy and
-- the development policy differ only by their row. Under the owner's Default A
-- the allowance dimension is principal plus UTC day: the development policy
-- `mvp-generation` allows an anonymous owner 20 generation jobs per UTC day
-- and a signed-in development user 100. `anonymous_limit` and
-- `signed_in_limit` are the largest number of reservations each kind of owner
-- may hold inside one window; the store picks between them by whether
-- `google_accounts` carries the owner. `window_minutes` is the length of the
-- fixed window, anchored at the Unix epoch and computed by the store from its
-- injected clock, so the same instant is in the same window on every
-- connection; 1440 minutes is exactly UTC midnight to midnight.
--
-- generation_quota_reservations holds one row per reservation. Its primary key
-- (owner_id, policy_id, job_id) is the job-idempotency rule itself: one job
-- reserves once under a policy, so a reconnect or a retry — even after the
-- window has rolled — can never buy a second reservation, and the store's
-- window-independent read of that key is what answers the retry with the
-- original reservation. `window_started_at` records the UTC day the
-- reservation spends, which is the count the limit check reads; the store
-- serializes one owner's window with a transaction-scoped advisory lock rather
-- than racing the count.
--
-- `reserved_at` and `window_started_at` are written by the store's injected
-- clock, not by the database's, so the boundary behaviour a test pins with a
-- fixed clock is the boundary behaviour production gets.

CREATE TABLE generation_quota_policies (
    id text PRIMARY KEY,
    -- The largest number of reservations an anonymous owner may hold in one
    -- window; at least one, because a zero limit is a policy that reserves
    -- nothing at all.
    anonymous_limit integer NOT NULL,
    -- The largest number of reservations a signed-in development user may
    -- hold in one window; at least one, for the same reason.
    signed_in_limit integer NOT NULL,
    -- The length of the policy's fixed window in minutes; at least one, because
    -- the window a reservation is charged to has to exist. 1440 is a UTC day.
    window_minutes integer NOT NULL,
    CONSTRAINT generation_quota_policies_anonymous_limit_present CHECK (anonymous_limit >= 1),
    CONSTRAINT generation_quota_policies_signed_in_limit_present CHECK (signed_in_limit >= 1),
    CONSTRAINT generation_quota_policies_window_present CHECK (window_minutes >= 1)
);

-- The development policy under Default A: UTC-day windows (1440 minutes,
-- epoch-aligned to midnight), 20 generation jobs per UTC day for anonymous
-- owners and 100 for signed-in development users. A test replaces this row's
-- values (or seeds its own policy) instead of trusting the seed.
INSERT INTO generation_quota_policies (id, anonymous_limit, signed_in_limit, window_minutes)
VALUES ('mvp-generation', 20, 100, 1440);

CREATE TABLE generation_quota_reservations (
    -- The owner the allowance belongs to, the same principal-shaped owner the
    -- lookup jobs are scoped with; no foreign key, because the ledger must be
    -- usable — and testable — before any route maps a caller to an owner.
    owner_id uuid NOT NULL,
    policy_id text NOT NULL REFERENCES generation_quota_policies (id),
    -- The start of the fixed window this reservation spends, epoch-anchored and
    -- a whole number of `window_minutes` long: the UTC day under Default A.
    window_started_at timestamptz NOT NULL,
    -- The job the reservation is charged to. No foreign key for the same
    -- reason as `owner_id`: the job ledger and the quota ledger are admitted
    -- together by the ticket that runs the worker, not by this schema.
    job_id uuid NOT NULL,
    -- When the reservation was charged, from the store's injected clock.
    reserved_at timestamptz NOT NULL,
    -- One reservation per (owner, policy, job): a job reserves once, so a
    -- second insert for the same job is refused by this key even across a
    -- window roll, and the store answers a retry with the row it finds here.
    CONSTRAINT generation_quota_reservations_pkey PRIMARY KEY (owner_id, policy_id, job_id)
);
