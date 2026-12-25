-- #160: community threads — accepted terms, likes on directed variants, and
-- sense discussion comments (part of #3).
--
--   terms_acceptances
--                      one account's acceptance of one terms document. The
--                      owner's 2026-12-20 "all defaults" settled the
--                      development terms id `dev-1`; the route refuses every
--                      other id before it reaches this table, and the primary
--                      key makes a repeat acceptance the conflict it is — the
--                      route answers the repeat 204 again without a second
--                      row. principal_id names the account principal the same
--                      way V5's `google_accounts.principal_id` does, with no
--                      foreign key for the same reason V5 documents: session
--                      principals live in `anonymous_sessions`, and whether a
--                      principal is an account is the google_accounts read.
--
--   variant_likes
--                      one account's like on one directed variant. The variant
--                      is #151's directed edge — a `directed_assertions` row —
--                      and the like hangs on that row's id, so the reverse
--                      direction of a claim is a second, separately-likable
--                      edge and never inherits the forward edge's count. The
--                      primary key `(principal_id, variant_id)` is the
--                      ticket's "at most one like per account and directed
--                      variant" as a structural fact: a repeated like
--                      conflicts here and is skipped, not doubled. The index
--                      serves the per-variant count the like route answers;
--                      the primary key indexes only the caller's own side.
--
--   sense_comments
--                      one comment on one sense's thread. The id is the
--                      thread's cursor: a database-generated numeric identity
--                      that increases with every comment, which is what makes
--                      `?before=<cursor>` an exclusive decimal walk the way
--                      V1's history cursor is. The composite index serves the
--                      thread read — one sense's comments newest-first under
--                      a cursor — which the primary key's global id order does
--                      not. author_principal_id carries no foreign key for the
--                      same reason V5 documents: it names the account
--                      principal the write route resolved, and an account's
--                      data outlives a soft delete.

CREATE TABLE terms_acceptances (
    principal_id uuid NOT NULL,
    terms_id text NOT NULL,
    accepted_at timestamptz NOT NULL,
    CONSTRAINT terms_acceptances_pkey PRIMARY KEY (principal_id, terms_id)
);

CREATE TABLE variant_likes (
    principal_id uuid NOT NULL,
    variant_id uuid NOT NULL REFERENCES directed_assertions (id) ON DELETE CASCADE,
    created_at timestamptz NOT NULL,
    -- At most one like per account and directed variant: a repeated like is
    -- this conflict, and the route skips it rather than storing a second row.
    CONSTRAINT variant_likes_pkey PRIMARY KEY (principal_id, variant_id)
);

-- The like route answers {liked, count} for one variant; the count reads every
-- like on that variant, and the primary key only indexes the caller's side.
CREATE INDEX variant_likes_by_variant ON variant_likes (variant_id);

CREATE TABLE sense_comments (
    -- The thread's cursor: increasing with every comment, exclusive-cursor
    -- pagination reads with `id < before`, and nothing here ever renumbers.
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    sense_id uuid NOT NULL REFERENCES senses (id) ON DELETE CASCADE,
    author_principal_id uuid NOT NULL,
    body text NOT NULL,
    created_at timestamptz NOT NULL
);

-- The thread read: one sense's comments, newest-first under a cursor.
CREATE INDEX sense_comments_by_sense ON sense_comments (sense_id, id);
