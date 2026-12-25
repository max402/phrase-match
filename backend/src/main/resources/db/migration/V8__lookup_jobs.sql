-- #153: the durable lookup job ledger — jobs, their scoped idempotency keys,
-- and their ordered event log (docs/plan/mvp-lookup-job-contract.md, part of #3).
--
-- lookup_jobs is the queue and the admission record at once, which is what §3
-- says it must be ("there is no queue outside that row — the queue *is* the set
-- of `queued` job rows"), so a claim is an update of a row and not a move
-- between tables:
--
--   owner_id + idempotency_key   §3's idempotency scope. This table only ever
--                              backs `POST /api/v1/lookup-jobs`, so the UNIQUE
--                              pair is exactly the scope §3 states for that
--                              route, and no caller can spend another caller's
--                              key. owner_id is the principal-shaped owner the
--                              ticket types submit with; §3 and §4 identify a
--                              caller to these routes by a digest of the
--                              client-generated device token, and nothing here
--                              fixes how that token becomes this owner — the
--                              route ticket has to settle the mapping before any
--                              route admits a job.
--   phrase / normalized_phrase / source_language / target_languages
--                              the accepted request, §3's field-by-field
--                              comparison inputs: the spelling as submitted and
--                              the canonical form kept apart the way V1 keeps
--                              them apart, and the target list as a text array
--                              because §3 makes target order part of the request.
--                              `source_language` with `normalized_phrase` is that
--                              canonical lookup key — the pair V1's
--                              card_documents is keyed on — and one active job
--                              per pair is what §3's `lookup_in_progress` refusal
--                              is made of.
--   request_digest             §3's canonical digest of those comparison fields,
--                              so an equivalence check is one digest comparison
--                              and a changed request cannot be mistaken for a
--                              replay.
--   status / attempt           §4's `queued | running | completed | failed` and
--                              §7's provider-attempt budget (at most 2 claims,
--                              so at most 2 provider calls per job).
--   lease_token / lease_expires_at
--                              §7's claim fencing: each claim writes a new token
--                              and an expiry, every later write by that claim
--                              succeeds only while the row still carries the
--                              token and the expiry has not passed, and clearing
--                              the token is what makes the next claim a different
--                              owner.
--
-- lookup_job_events is the log §5 replays: one row per event, numbered from 1
-- per job with no gaps, ordered by that number, with exactly one terminal frame
-- and nothing after it. The payload is stored as the text the server framed,
-- not as jsonb, because §5 promises replayed frames byte-identical to their live
-- forms and jsonb rewrites key order and whitespace.

CREATE TABLE lookup_jobs (
    id uuid PRIMARY KEY,
    -- The owner the ticket types submit and the scoped reads with, carried from
    -- the first insert so every scoped read filters on it the way V4's history
    -- rows do; a job with no owner is unreadable by §4's ordered check, so this
    -- column is never null. §3 and §4 identify a job's caller by a digest of the
    -- client-generated device token, which the route stores with the row; how the
    -- token becomes this owner is the route ticket's to settle, not this table's.
    owner_id uuid NOT NULL,
    idempotency_key text NOT NULL,
    phrase text NOT NULL,
    normalized_phrase text NOT NULL,
    source_language text NOT NULL,
    -- Stored as an array, in the submitted order: reordering the two labels is
    -- changed content (§3), so order cannot be lost on the way in.
    target_languages text[] NOT NULL,
    request_digest text NOT NULL,
    status text NOT NULL,
    attempt integer NOT NULL,
    -- Null exactly while a job carries no claim.
    lease_token uuid,
    lease_expires_at timestamptz,
    -- Server-owned clocks: §4 reports both, and §7's queue order is this column.
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    -- §3's idempotency scope: one key per owner for this route, for as long as
    -- the job it bound lives (§6's purge frees the string again).
    CONSTRAINT lookup_jobs_owner_key_unique UNIQUE (owner_id, idempotency_key),
    CONSTRAINT lookup_jobs_key_present CHECK (char_length(idempotency_key) BETWEEN 1 AND 200),
    -- §4's four statuses and nothing else; a fifth spelling is a bug, not a state.
    CONSTRAINT lookup_jobs_status_known CHECK (status IN ('queued', 'running', 'completed', 'failed')),
    -- §7's budget: two claims per job, so `claimNext` can never be called into a
    -- third provider call by a bug in the worker.
    CONSTRAINT lookup_jobs_attempt_budget CHECK (attempt BETWEEN 0 AND 2),
    -- §3's comparison input: the canonical key exists, so a job can never be
    -- admitted for a phrase that normalizes to nothing.
    CONSTRAINT lookup_jobs_canonical_key_present CHECK (normalized_phrase <> ''),
    CONSTRAINT lookup_jobs_targets_nonempty CHECK (cardinality(target_languages) >= 1),
    CONSTRAINT lookup_jobs_digest_shape CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    -- A claim's token and its expiry are written together, by one claim.
    CONSTRAINT lookup_jobs_lease_pair CHECK ((lease_token IS NULL) = (lease_expires_at IS NULL)),
    -- `queued` carries no claim, `running` carries exactly one, and a terminal
    -- job's lease is its own business (§7: the sweep clears an expired lease, the
    -- final commit may keep or clear its own).
    CONSTRAINT lookup_jobs_claim_matches_status CHECK (
        (status = 'queued' AND lease_token IS NULL)
        OR (status = 'running' AND lease_token IS NOT NULL)
        OR status IN ('completed', 'failed')
    )
);

-- The queue walk (§7) is the oldest unlocked queued job that still has claim
-- budget, so the index leads with the order and the partial predicate keeps both
-- a terminal job and a budget-spent job out of it entirely.
CREATE INDEX lookup_jobs_queue ON lookup_jobs (created_at, id)
    WHERE status = 'queued' AND attempt < 2;

-- §3's `lookup_in_progress`: a submit with an unused key is refused while another
-- job for the same canonical lookup key is `queued` or `running`, under any owner,
-- so one phrase can never hold two live jobs and two paid provider calls. The
-- predicate is what makes it a rule about *live* jobs only — the first job to go
-- terminal leaves its canonical key free for the next submit, which is the point
-- of §3's "wait and resubmit with a new key" row — and leading with
-- source_language keeps it the same key V1's card_documents is keyed on.
CREATE UNIQUE INDEX lookup_jobs_one_active_per_canonical_key ON lookup_jobs (source_language, normalized_phrase)
    WHERE status IN ('queued', 'running');

CREATE TABLE lookup_job_events (
    -- The purge path (§6) deletes the job row, and the log goes with it: the
    -- contract promises replay can never see a gap inside a job's life.
    job_id uuid NOT NULL REFERENCES lookup_jobs (id) ON DELETE CASCADE,
    -- §5's per-job event number, decimal, from 1, no gaps. The primary key is the
    -- cursor read: `job_id = ? and seq > ? order by seq` walks it in order.
    seq bigint NOT NULL,
    event_type text NOT NULL,
    payload text NOT NULL,
    recorded_at timestamptz NOT NULL,
    PRIMARY KEY (job_id, seq),
    CONSTRAINT lookup_job_events_seq_positive CHECK (seq >= 1),
    -- §5's five public event names. A name outside the set is a frame no client
    -- of this contract can interpret.
    CONSTRAINT lookup_job_events_type_known CHECK (
        event_type IN ('accepted', 'progress', 'preview', 'complete', 'lookup_error')
    ),
    -- One JSON object per `data:` line (§5), so an empty payload is no payload.
    CONSTRAINT lookup_job_events_payload_present CHECK (payload <> '')
);

-- §5's "exactly one terminal frame, and nothing after it", pinned where a bug
-- cannot talk past it: `complete` and `lookup_error` share one slot per job.
CREATE UNIQUE INDEX lookup_job_events_one_terminal ON lookup_job_events (job_id)
    WHERE event_type IN ('complete', 'lookup_error');
