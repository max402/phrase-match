-- #158: one history row per finished lookup job, whatever the job's outcome.
--
-- The version is V12, not the next free number on the branch this was written
-- on. #154's generation-quota ledger and #160's community threads took V9 and
-- V10 while it was open, and V11 is #161's change-proposals migration's number,
-- chosen from a base that already has the two above. Two migrations claiming one
-- version stop Flyway before either runs, while a gap in the sequence costs it
-- nothing, so this takes the first number no open migration claims instead of
-- gambling on merge order. Nothing here depends on what those three added: they
-- touch `generation_quota_*`, `terms_acceptances`, `variant_likes` and
-- `sense_comments`, and this one touches only `lookup_history`.
--
-- V1 made `lookup_history` the log of *successful* submissions: `card_id` was
-- NOT NULL because a row without a card it resolved was not a lookup the PoC
-- contract counted, and ON DELETE CASCADE said a history row outlives its card
-- by nothing. #308's owner decision ("lookup history should keep all lookups,
-- even wrong", docs/plan/mvp-lookup-job-contract.md §3 History) turns the table
-- into the log of every *attempt*, which needs three changes:
--
--   card_id nullable        a job that ended in a typed failure committed its
--                         history row and no card, so the column cannot stay
--                         NOT NULL. §3 states the client-visible shape the same
--                         way: `cardId` is the winning card's UUID when
--                         `outcome` is `completed` and null otherwise, and
--                         clients must accept the null.
--   ON DELETE SET NULL    an attempt row is a fact about the past, so deleting
--                         the card it resolved must not take the attempt with
--                         it. The referential check stays in place and the link
--                         is what gives way instead of the row: the column can
--                         hold a card id or null, and never a card id that no
--                         longer names a readable card. §6's purge already keeps
--                         every history row for the same reason — the row is
--                         kept even when nothing else about the lookup survives.
--   outcome               `completed` or the attempt's terminal error code
--                         (§3's fixed vocabulary), so one list can show a wrong
--                         lookup without inventing a second table. The default
--                         is `completed` because that is what every row written
--                         before this migration is: V1 and V4 recorded only
--                         submissions that resolved a card, and a writer that
--                         records no outcome is describing a completed lookup.
--
-- The column set the attempt row carries is otherwise V1's and V4's —
-- `principal_id` (nullable, the owner the row is scoped to), the submitted
-- phrase and source language exactly as sent, and `looked_up_at` — and V1's two
-- indexes stay: the id primary key is §4's paging cursor, `lookup_history_by_card`
-- is the card side of the same rows, and null `card_id` values simply sit at the
-- near end of that index instead of being unreadable.

ALTER TABLE lookup_history ALTER COLUMN card_id DROP NOT NULL;

-- The default constraint name is the one V1's inline REFERENCES gave this
-- foreign key; it is replaced rather than dropped outright so the referential
-- check itself survives the change of delete behavior.
ALTER TABLE lookup_history DROP CONSTRAINT lookup_history_card_id_fkey;
ALTER TABLE lookup_history ADD CONSTRAINT lookup_history_card_id_fkey
    FOREIGN KEY (card_id) REFERENCES card_documents (id) ON DELETE SET NULL;

ALTER TABLE lookup_history ADD COLUMN outcome text NOT NULL DEFAULT 'completed';

-- §3 fixes the outcome vocabulary, so a fifth spelling is a bug and not a
-- state — the same rule V8 draws around job statuses and event names. The list
-- is §3's whole set: the job paths (#158) write `completed` and the terminal
-- `lookup_error` codes, and the rest belong to the refused submits #308 put in
-- the same list.
ALTER TABLE lookup_history ADD CONSTRAINT lookup_history_outcome_known CHECK (
    outcome IN (
        'completed',
        'invalid_request', 'missing_idempotency_key', 'unauthorized', 'job_unauthorized',
        'lookup_in_progress', 'idempotency_conflict', 'rate_limited', 'busy', 'storage_failure',
        'unsupported_phrase', 'invalid_provider_output', 'provider_timeout',
        'provider_unavailable', 'provider_uncertain'
    )
);
