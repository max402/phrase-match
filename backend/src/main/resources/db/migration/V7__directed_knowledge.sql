-- #150: directed, sense-level knowledge (#108's reviewed ontology sketch).
--
-- V1 stores one card per normalized source key; these tables separate the
-- MVP's entities so evidence for one meaning or direction stays distinct:
--
--   expressions        a surface phrase in one language, plus its normalized
--                      form — the display form never doubles as an identity;
--   meaning_knots      the language-independent semantic situation around
--                      which senses can be compared; senses point at knots,
--                      knots never point at senses;
--   senses             one conventional meaning of one expression; polysemy
--                      is one expression row with several sense rows;
--   evidence           a source and a locator pair; the same locator cited by
--                      two assertions is one row;
--   directed_assertions
--                      one sense claimed as a counterpart of another, in one
--                      direction only. There is no undirected equivalence and
--                      no reverse edge is inferred: reversing a claim is a
--                      second, separately stored assertion;
--   assertion_evidence
--                      which evidence supports which assertion.
--
-- The V1 catalog coexists: nothing here reads or rewrites card_documents or
-- lookup_history, and the PoC cards are a separate catalog, not migrated rows.
--
-- Ids are uuid primary keys like V1's; the importer derives them from the
-- record's own key (name-based UUIDs), so a repeated import files the same
-- records under the same ids and every UNIQUE constraint below is what makes
-- the import repeatable.

CREATE TABLE expressions (
    id uuid PRIMARY KEY,
    language text NOT NULL,
    display_text text NOT NULL,
    normalized_text text NOT NULL,
    -- Identity is the pair V1 keys cards by: a normalized phrase means one
    -- expression per language, whatever display forms arrive for it.
    CONSTRAINT expressions_language_normalized_unique UNIQUE (language, normalized_text)
);

CREATE TABLE meaning_knots (
    id uuid PRIMARY KEY,
    label text NOT NULL,
    CONSTRAINT meaning_knots_label_unique UNIQUE (label)
);

CREATE TABLE senses (
    id uuid PRIMARY KEY,
    expression_id uuid NOT NULL REFERENCES expressions (id) ON DELETE CASCADE,
    -- The sense's key within its expression ("s1", "s2", ...): the identity
    -- a seed and its imports share, distinct per expression.
    sense_key text NOT NULL,
    gloss text NOT NULL,
    -- A sense may be unclassified; the knot links what is classified.
    meaning_knot_id uuid REFERENCES meaning_knots (id),
    CONSTRAINT senses_expression_key_unique UNIQUE (expression_id, sense_key)
);

-- Senses are read along the knot side (what hangs on one knot) as well as
-- from the expression side, which the UNIQUE constraint above already indexes.
CREATE INDEX senses_by_meaning_knot ON senses (meaning_knot_id);

CREATE TABLE evidence (
    id uuid PRIMARY KEY,
    source text NOT NULL,
    locator text NOT NULL,
    CONSTRAINT evidence_source_locator_unique UNIQUE (source, locator)
);

CREATE TABLE directed_assertions (
    id uuid PRIMARY KEY,
    source_sense_id uuid NOT NULL REFERENCES senses (id) ON DELETE CASCADE,
    target_sense_id uuid NOT NULL REFERENCES senses (id) ON DELETE CASCADE,
    -- #108's controlled vocabularies, enforced where a bug cannot talk past
    -- them: kind says what the claim asserts, review_status says what review
    -- has decided. rank is the explicit reviewer-assigned position (1 = best)
    -- an accepted variant edge carries; it is data, not arrival order, and it
    -- stays null until a reviewer sets it.
    kind text NOT NULL,
    review_status text NOT NULL,
    rank integer,
    -- One claim per directed pair: the reverse direction is its own pair, so
    -- a reversed import can never collide with — or silently overwrite — the
    -- forward claim, and a repeated import of the same claim conflicts here.
    CONSTRAINT directed_assertions_pair_unique UNIQUE (source_sense_id, target_sense_id),
    CONSTRAINT directed_assertions_distinct_senses CHECK (source_sense_id <> target_sense_id),
    CONSTRAINT directed_assertions_kind_known CHECK (kind IN ('variant', 'warning')),
    CONSTRAINT directed_assertions_review_status_known CHECK (review_status IN ('unreviewed', 'accepted', 'rejected')),
    CONSTRAINT directed_assertions_rank_positive CHECK (rank IS NULL OR rank >= 1)
);

-- The outbound adjacency walk (#108 §4) reads a sense's outgoing assertions
-- through the UNIQUE pair index above; the inbound side — every claim aimed
-- at one sense — needs this index.
CREATE INDEX directed_assertions_by_target ON directed_assertions (target_sense_id);

CREATE TABLE assertion_evidence (
    assertion_id uuid NOT NULL REFERENCES directed_assertions (id) ON DELETE CASCADE,
    evidence_id uuid NOT NULL REFERENCES evidence (id) ON DELETE CASCADE,
    PRIMARY KEY (assertion_id, evidence_id)
);

-- Evidence is read from its citing assertions too (what supports this
-- locator); the primary key indexes only the other direction.
CREATE INDEX assertion_evidence_by_evidence ON assertion_evidence (evidence_id);