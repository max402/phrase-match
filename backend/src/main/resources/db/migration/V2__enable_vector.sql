-- #146: enable the pgvector extension on the development and test
-- databases. The compose image (pgvector/pgvector:1.0.0-pg18) ships the
-- extension's control and library files, so this is the same on every
-- database the migrations run against. IF NOT EXISTS keeps the migration a
-- no-op on a database where the extension is already installed, and beneath
-- the existing Flyway path it applies to blank and pre-V2 databases alike.
--
-- Dimensions, indexes, and jOOQ configuration are out of scope (#146): this
-- migration only registers the extension so later migrations and the V1
-- card_documents / lookup_history tables can use vector types.

CREATE EXTENSION IF NOT EXISTS vector;