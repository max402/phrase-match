-- GH-155: anonymous installation sessions (#3's server-recognized principals).
--
-- One row per issued anonymous session. The credential handed to the client
-- is never stored: `credential_verifier` holds a SHA-256 digest of it, so a
-- database read exposes no bearer secret, and the lookup is one unique-index
-- probe on the verifier. `principal_id` names the installation principal the
-- session resolves to; each anonymous creation issues a fresh one, and the
-- column exists separately from the row `id` so a later migration can attach
-- more than one live session to one installation without rewriting history.
--
-- Lifetime is expiry-only: no renewal and no revocation column — a session is
-- current exactly while `expires_at` is in the future, which is what the
-- service checks against its injected clock.

CREATE TABLE anonymous_sessions (
    id uuid PRIMARY KEY,
    principal_id uuid NOT NULL,
    credential_verifier text NOT NULL,
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    CONSTRAINT anonymous_sessions_verifier UNIQUE (credential_verifier),
    CONSTRAINT anonymous_sessions_expiry CHECK (expires_at > created_at)
);
