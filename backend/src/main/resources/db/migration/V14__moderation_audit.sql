-- #164: review proposals and audit publication decisions (part of #3).
--
-- Two changes, one migration. The owner's "all defaults" answer on #164
-- fixes the proposal review policy: pending becomes approved or rejected;
-- a stale base is a conflict and stays unpublished; the queue is oldest
-- first; approval updates the published projection in the same
-- transaction; the audit keeps actor, action, target, reason and
-- timestamp. This migration carries the two schema facts that policy
-- needs.
--
--   community_proposals.status
--                     V11 pinned the vocabulary to `pending` with its own
--                     CHECK, exactly as its comment says #164 would extend:
--                     the approve and reject verdicts land here, so the
--                     pin is replaced by the full review vocabulary. No
--                     stored row changes meaning — every row V11 wrote is
--                     `pending`, and the new CHECK admits it unchanged.
--
--   moderation_audit
--                     one row per recorded moderation action — the first
--                     audit writer is the proposal decision, so every row
--                     this migration's first writer produces is an
--                     `approve` or a `reject` against a `proposal` target.
--                     The five retained fields the owner's answer fixes
--                     are the columns: `actor_principal_id` is the accepted
--                     administrator's principal — the account id V5 keys,
--                     with no foreign key for the reason V5, V10 and V11
--                     document: session principals live in
--                     `anonymous_sessions`, and whether a principal is an
--                     account is the `google_accounts` read; `action` is
--                     the verdict vocabulary, CHECK-pinned to the same two
--                     values the status CHECK above adds; `target_kind`
--                     and `target_id` name what was acted on — the
--                     proposal's database-generated numeric id — with the
--                     kind CHECK-pinned to `proposal` because the proposal
--                     decision is the only target this writer has;
--                     `reason` is the moderator's stated reason, nullable
--                     because a decision may carry none; and `created_at`
--                     is the stored instant, truncated to the microseconds
--                     `timestamptz` keeps before it is written. The id is
--                     the same database-generated numeric identity
--                     `sense_comments` and `community_proposals` use: it
--                     increases with every recorded action, which is what
--                     makes an audit read an id-ordered one.
--
-- The audit row and the publication it records are written in one
-- transaction by the moderation store, so a failed audit insert rolls the
-- projection change and the proposal status back with it — which is why
-- the table exists independently of the proposal table and carries no
-- foreign key to it.

ALTER TABLE community_proposals
    DROP CONSTRAINT community_proposals_status_pending;

ALTER TABLE community_proposals
    ADD CONSTRAINT community_proposals_status_review CHECK (status IN ('pending', 'approved', 'rejected'));

CREATE TABLE moderation_audit (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    actor_principal_id uuid NOT NULL,
    action text NOT NULL,
    target_kind text NOT NULL,
    target_id bigint NOT NULL,
    reason text,
    created_at timestamptz NOT NULL,
    CONSTRAINT moderation_audit_action CHECK (action IN ('approve', 'reject')),
    CONSTRAINT moderation_audit_target_kind CHECK (target_kind = 'proposal')
);

-- The target's audit trail: every recorded action against one proposal,
-- in the order they were recorded. The primary key indexes the global id
-- order; this index serves the per-target read, the same reason V11's
-- `community_proposals_by_proposer` exists.
CREATE INDEX moderation_audit_by_target ON moderation_audit (target_kind, target_id);
