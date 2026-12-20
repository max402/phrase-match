-- GH-156: scope server history and preferences to the current principal.
--
-- `lookup_history` gains a nullable `principal_id` naming the installation
-- principal that owns the row. The column is nullable on purpose: the
-- approved legacy-row policy (owner decision 2026-12-20, "all defaults",
-- Default A) keeps the shared, unscoped PoC history on the local v1 path
-- only — legacy rows keep a NULL owner, are never transferred to an
-- account, and the v2 scoped reads filter them out by requiring an owner
-- match. No backfill runs here; NULL *is* the legacy fate.
--
-- The scoped v2 read walks one owner's rows by id descending under an
-- exclusive cursor, so the index leads with `principal_id` and carries `id`:
-- owner filtering happens before cursor filtering and the limit, one index
-- range scan.
--
-- `principal_preferences` holds one row per principal that has ever saved
-- preferences; a principal without a row reads the typed value's defaults.
-- The approved server-owned fields (Default A) are the target language
-- selection and the UI language; the target list is the contract's wire
-- labels, stored as a text array in the submitted order.

ALTER TABLE lookup_history ADD COLUMN principal_id uuid;

CREATE INDEX lookup_history_by_principal ON lookup_history (principal_id, id);

CREATE TABLE principal_preferences (
    principal_id uuid PRIMARY KEY,
    target_languages text[] NOT NULL,
    ui_language text NOT NULL,
    CONSTRAINT principal_preferences_targets_nonempty CHECK (cardinality(target_languages) >= 1),
    CONSTRAINT principal_preferences_ui_language_present CHECK (ui_language <> '')
);
