-- #162: content reports for moderator review (part of #3).
--
-- A report records one signed-in account's objection to one stored comment
-- or one stored sense — the owner's 2026-12-20 "all defaults" settled the
-- reportable targets and reasons: comments and senses, spam, abuse or
-- other. Nothing here changes the reported content: the report is a
-- separate row a moderator reviews, and #165 is what acts on it.
--
--   reports
--                     one report. The id is the same database-generated
--                     numeric identity `sense_comments` (V10) and
--                     `community_proposals` (V11) use: it increases with
--                     every report and is the reportId the route answers.
--                     `reporter_principal_id` names the account principal
--                     the same way V10's `sense_comments.author_principal_id`
--                     does, with no foreign key for the reason V5 documents:
--                     session principals live in `anonymous_sessions`, and
--                     whether a principal is an account is the
--                     `google_accounts` read. `target_type` and `target_id`
--                     name the reported content — a `sense_comments` row or
--                     a `senses` row — and the CHECK pins the vocabulary
--                     #162 defines. `target_id` is text, not uuid, because
--                     the two target tables do not share an id shape: a
--                     comment is named by `sense_comments`'s bigint cursor
--                     as its route spells it in decimal, a sense by its
--                     dashed UUID — so the column holds whichever id the
--                     target kind's route answers, and no single foreign
--                     key can serve both tables. The report store checks
--                     the target's existence before it writes, so an
--                     unknown target stores nothing. `reason` is the
--                     reporter's one word for why, pinned to the owner's
--                     vocabulary.
--                     `status` is `pending` for every row this ticket
--                     writes; #165's review verdicts arrive with their own
--                     migration that extends the vocabulary. `created_at`
--                     is the stored instant, truncated to the microseconds
--                     `timestamptz` keeps before it is written.
--
-- The idempotence rule is structural: the unique constraint on
-- (reporter_principal_id, target_type, target_id) is the owner's "a repeat
-- report is idempotent" — a second report of the same target by the same
-- account conflicts here, the store skips it rather than storing a second
-- row, and the route answers 200 with the stored reportId whatever the
-- second reason is.

CREATE TABLE reports (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reporter_principal_id uuid NOT NULL,
    target_type text NOT NULL,
    target_id text NOT NULL,
    reason text NOT NULL,
    status text NOT NULL DEFAULT 'pending',
    created_at timestamptz NOT NULL,
    -- Every row #162 writes is pending; #165 extends this vocabulary with
    -- its own migration when the review verdicts land.
    CONSTRAINT reports_status_pending CHECK (status = 'pending'),
    CONSTRAINT reports_target_type CHECK (target_type IN ('comment', 'sense')),
    CONSTRAINT reports_reason CHECK (reason IN ('spam', 'abuse', 'other')),
    -- A repeat report is this conflict: one report per account and target,
    -- whatever the reason.
    CONSTRAINT reports_reporter_target_key UNIQUE (reporter_principal_id, target_type, target_id)
);