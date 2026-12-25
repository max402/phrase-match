-- #161: change proposals for moderator review (part of #3).
--
-- A proposal records one writer's proposed correction to one sense's label —
-- the sense's stored gloss is its published label — against the sense's
-- current revision. Nothing here changes published knowledge: the proposal
-- is a separate row a moderator reviews, and #164's approval is what will
-- apply it. The owner's 2026-12-25 answer on #161 (option A) fixes what a
-- writer may propose: the sense's label, 1-200 characters, plus an optional
-- note of at most 1000, against the current revision.
--
--   senses.revision
--                     the sense's current revision — the number a proposal's
--                     `base_revision` is compared against, and the 409 the
--                     ticket fixes exists to answer. #150's senses carried
--                     no revision to compare; this column adds the one the
--                     rule needs. Every sense starts at 1, the same floor V1
--                     pins on `card_documents.revision`, and nothing in this
--                     ticket renumbers a sense: a proposal never changes
--                     published knowledge, so #164's apply is what will
--                     advance a revision when an approved proposal lands.
--
--   community_proposals
--                     one proposed change. The id is the same database-
--                     generated numeric identity `sense_comments` uses: it
--                     increases with every proposal, which is what makes the
--                     proposer's own list an `id`-descending newest-first
--                     read. `sense_id` names the sense the proposal targets;
--                     `base_revision` is the sense revision the proposal was
--                     written against, the value the route compares with
--                     `senses.revision` before it stores anything;
--                     `proposer_principal_id` names the account principal the
--                     same way V10's `sense_comments.author_principal_id`
--                     does, with no foreign key for the reason V5 and V10
--                     document: session principals live in
--                     `anonymous_sessions`, and whether a principal is an
--                     account is the `google_accounts` read. `label` is the
--                     proposed replacement label, trimmed and bounded
--                     1-200 code points by the service; `note` is the
--                     optional proposer note, nullable and bounded at 1000
--                     code points. `status` is `pending` for every row this
--                     ticket writes — the CHECK pins the vocabulary #161
--                     defines, and #164's approve and reject verdicts arrive
--                     with their own migration. `created_at` is the stored
--                     instant, truncated to the microseconds `timestamptz`
--                     keeps before it is written.
--
-- The duplicate rule is a service verdict, not a constraint: the same
-- proposer, sense, label and note answer 200 with the existing row while it
-- is still `pending`, and the proposal store decides that inside the one
-- transaction that also checks the sense's existence and its revision, the
-- way `JooqCommunityStore` keeps a like and its count whole.

ALTER TABLE senses ADD COLUMN revision bigint NOT NULL DEFAULT 1;

ALTER TABLE senses
    ADD CONSTRAINT senses_revision_positive CHECK (revision >= 1);

CREATE TABLE community_proposals (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    sense_id uuid NOT NULL REFERENCES senses (id) ON DELETE CASCADE,
    base_revision bigint NOT NULL,
    proposer_principal_id uuid NOT NULL,
    label text NOT NULL,
    note text,
    status text NOT NULL DEFAULT 'pending',
    created_at timestamptz NOT NULL,
    -- Every row #161 writes is pending; #164 extends this vocabulary with
    -- its own migration when the review verdicts land.
    CONSTRAINT community_proposals_status_pending CHECK (status = 'pending')
);

-- The proposer's own list: one account's proposals, newest first. The
-- primary key indexes the global id order; this index serves the caller's
-- side, the same reason V10's `variant_likes_by_variant` exists.
CREATE INDEX community_proposals_by_proposer ON community_proposals (proposer_principal_id, id);