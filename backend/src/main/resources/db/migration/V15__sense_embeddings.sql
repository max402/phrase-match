-- #167: sense embeddings for vector candidate retrieval (part of #3).
--
-- Owner Default A (decision of 2026-12-20, #167): a deterministic fixture
-- adapter for development; dimension 384; model id "fixture-384"; cosine
-- distance; similarity cutoff 0.75; candidate limit 10; only normalized
-- expression text reaches the adapter; an exact stored hit skips embeddings.
--
-- One row per sense per embedding model version. The version travels on
-- every row, so a vector written by one adapter is never compared against a
-- vector written by another: candidate retrieval filters on model version
-- compatibility, and re-embedding under a new model files new rows beside
-- the old ones instead of overwriting them.
--
-- The dimension is pinned by the column type: pgvector rejects a vector of
-- any other length, so an adapter that disagrees with the agreed dimension
-- fails at the write instead of storing a shape retrieval cannot read.
--
-- Catalog scope is structural, not a column: sense_id references the V7
-- directed-knowledge catalog's senses, so an embedding exists only for a
-- sense of that catalog and the V1 card catalog stays untouched. The sense's
-- language is read through senses -> expressions at query time, which is
-- where the approved-language filter is applied; storing it twice here could
-- only drift from the expression it belongs to.
--
-- No index beyond the primary key: the development fixture is small enough
-- that exact cosine search (a sequential scan with the <=> operator) is the
-- honest answer, and an approximate index would make the fixture's pinned
-- order approximate too. A scale ticket adds the index when it is earned.

CREATE TABLE sense_embeddings (
    sense_id uuid NOT NULL REFERENCES senses (id) ON DELETE CASCADE,
    model_version text NOT NULL,
    embedding vector(384) NOT NULL,
    -- One vector per sense per model version: the version is part of the
    -- row's identity, never a variant of one row.
    PRIMARY KEY (sense_id, model_version)
);