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
-- the development policy differ only by their row. `reservation_limit` is the
-- largest number of reservations one owner may hold inside one window;
-- `window_minutes` is the length of the fixed window, anchored at the Unix
-- epoch and computed by the store from its injected clock, so the same instant
-- is in the same window on every connection. The single development policy
-- `mvp-generation` is seeded here with the same limit for anonymous and
-- signed-in owners: the ledger tells owners apart by `owner_id` alone and draws
-- no anonymous/account distinction of its own.
--
-- generation_quota_reservations holds one row per reservation. Its primary key
-- (owner_id, policy_id, window_started_at, job_id) is the job-idempotency rule
-- itself: re-reserving the same job in the same window hits the same key, so a
-- reconnect or a retry can never buy a second reservation, and the store's
-- read of that key is what answers the retry with the original reservation.
-- The leading triple is also the whole allowance count — "how many jobs does
-- this owner hold in this window" is an index scan on the primary key — so the
-- limit check and the insert read the same rows, and the store serializes one
-- owner's window with a transaction-scoped advisory lock rather than racing
-- the count.
--
-- `reserved_at` and `window_started_at` are written by the store's injected
-- clock, not by the database's, so the boundary behaviour a test pins with a
-- fixed clock is the boundary behaviour production gets.

CREATE TABLE generation_quota_policies (
    id text PRIMARY KEY,
    -- The largest number of reservations one owner may hold in one window; at
    -- least one, because a zero limit is a policy that reserves nothing at all.
    reservation_limit integer NOT NULL,
    -- The length of the policy's fixed window in minutes; at least one, because
    -- the window a reservation is charged to has to exist.
    window_minutes integer NOT NULL,
    CONSTRAINT generation_quota_policies_limit_present CHECK (reservation_limit >= 1),
    CONSTRAINT generation_quota_policies_window_present CHECK (window_minutes >= 1)
);

-- The development policy: one shared limit for anonymous and signed-in owners,
-- ten reservations per fixed hour. A test replaces this row's values (or seeds
-- its own policy) instead of trusting the seed.
INSERT INTO generation_quota_policies (id, reservation_limit, window_minutes)
VALUES ('mvp-generation', 10, 60);

CREATE TABLE generation_quota_reservations (
    -- The owner the allowance belongs to, the same principal-shaped owner the
    -- lookup jobs are scoped with; no foreign key, because the ledger must be
    -- usable — and testable — before any route maps a caller to an owner.
    owner_id uuid NOT NULL,
    policy_id text NOT NULL REFERENCES generation_quota_policies (id),
    -- The start of the fixed window this reservation spends, epoch-anchored and
    -- a whole number of `window_minutes` long.
    window_started_at timestamptz NOT NULL,
    -- The job the reservation is charged to. No foreign key for the same
    -- reason as `owner_id`: the job ledger and the quota ledger are admitted
    -- together by the ticket that runs the worker, not by this schema.
    job_id uuid NOT NULL,
    -- When the reservation was charged, from the store's injected clock.
    reserved_at timestamptz NOT NULL,
    -- One reservation per (owner, policy, window, job): the same-job retry is
    -- this key hit twice, and the store answers the second hit with the row it
    -- finds here. The leading triple is the allowance count's index.
    CONSTRAINT generation_quota_reservations_pkey PRIMARY KEY (owner_id, policy_id, window_started_at, job_id)
);