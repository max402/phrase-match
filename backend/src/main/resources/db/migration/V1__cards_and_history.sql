-- T-005: canonical card documents and lookup history (poc-plan §3).
--
-- card_documents holds one row per canonical key (source_language,
-- normalized_phrase) — §3's stored key. The UNIQUE constraint is the index the
-- lookup path reads, so a stored hit is one index probe (poc-plan §6 keeps
-- that path inside a 250 ms budget). Content is §3's JSONB card projection;
-- relational columns carry what §3 says the database owns: identity, revision,
-- provenance, and time.
--
-- lookup_history holds one row per successful submission, repeats included
-- (§3). Its bigint identity ids are the §4 paging cursor and arrive increasing
-- by construction. Each row links to the card it resolved, and ON DELETE
-- CASCADE says a history row outlives its card by nothing.

CREATE TABLE card_documents (
    id uuid PRIMARY KEY,
    source_language text NOT NULL,
    normalized_phrase text NOT NULL,
    content jsonb NOT NULL,
    revision bigint NOT NULL,
    origin text NOT NULL,
    provider text,
    model text,
    prompt_version text,
    updated_at timestamptz NOT NULL,
    CONSTRAINT card_documents_key UNIQUE (source_language, normalized_phrase),
    CONSTRAINT card_documents_revision_positive CHECK (revision >= 1),
    CONSTRAINT card_documents_origin_known CHECK (origin IN ('seed', 'generated')),
    -- §3's provenance shapes, enforced where a bug cannot talk past them:
    -- seed rows carry no provider fields, generated rows carry all three.
    CONSTRAINT card_documents_seed_provenance CHECK (
        origin <> 'seed' OR (provider IS NULL AND model IS NULL AND prompt_version IS NULL)
    ),
    CONSTRAINT card_documents_generated_provenance CHECK (
        origin <> 'generated' OR (provider IS NOT NULL AND model IS NOT NULL AND prompt_version IS NOT NULL)
    )
);

CREATE TABLE lookup_history (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    card_id uuid NOT NULL REFERENCES card_documents (id) ON DELETE CASCADE,
    phrase text NOT NULL,
    source_language text NOT NULL,
    looked_up_at timestamptz NOT NULL
);

-- History is read along the card side too (the cascade delete path and any
-- per-card read), while the §4 page walks the primary key.
CREATE INDEX lookup_history_by_card ON lookup_history (card_id);
