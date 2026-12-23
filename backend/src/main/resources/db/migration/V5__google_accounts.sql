-- GH-159: Google accounts — the durable identity a signed-in session resolves to.
--
-- One row per Google account, keyed on the verified provider subject: the `sub`
-- claim of a signature-verified ID token. That subject is the stable identity,
-- so a repeat sign-in for one subject returns this row's `principal_id` no
-- matter what the token's display profile says, while `email` and
-- `display_name` are the mutable profile refreshed from the newest verified
-- claims (blank is stored as NULL, which is what the CHECKs below pin). The ID
-- token itself is never stored: this row keeps what the claims assert, not the
-- credential that carried them.
--
-- `principal_id` is the account principal — the principal a signed-in session
-- resolves to and the owner #156's `lookup_history.principal_id` and
-- `principal_preferences` rows are repointed at when an installation signs in.
-- That is why this migration adds no history or preferences table of its own:
-- signing in transfers the rows the installation already owns.
--
-- `anonymous_sessions` keeps its V3 name and holds every live session,
-- anonymous or account-owned: whether a principal is an account comes from
-- whether this table carries its `principal_id`, so issuing and resolving a
-- session stays the single GH-155 path. For the same reason there is no
-- foreign key from `anonymous_sessions.principal_id` here — that column names
-- installation principals as well.
--
-- `google_sign_in_nonces` is the second table: the server-issued nonce a
-- sign-in must present. One row is one outstanding nonce, bound to the
-- principal it was issued to, and the exchange consumes the row in its own
-- transaction — a nonce that is unknown, expired, already used, or issued to
-- somebody else matches no row and the sign-in is refused. Like
-- `anonymous_sessions.credential_verifier`, it stores only a SHA-256 digest of
-- the value the client holds, so the bearer value itself is in no stored field.
-- `expires_at` is short-lived by policy (`GoogleAccountExchange.NONCE_TTL`);
-- the exchange deletes expired rows as it issues, so nothing accumulates.

CREATE TABLE google_sign_in_nonces (
    nonce_verifier text PRIMARY KEY,
    principal_id uuid NOT NULL,
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    CONSTRAINT google_sign_in_nonces_expiry CHECK (expires_at > created_at)
);

CREATE TABLE google_accounts (
    principal_id uuid PRIMARY KEY,
    provider_subject text NOT NULL,
    email text,
    display_name text,
    created_at timestamptz NOT NULL,
    CONSTRAINT google_accounts_subject UNIQUE (provider_subject),
    CONSTRAINT google_accounts_subject_present CHECK (provider_subject <> ''),
    CONSTRAINT google_accounts_email_present CHECK (email IS NULL OR email <> ''),
    CONSTRAINT google_accounts_display_name_present CHECK (display_name IS NULL OR display_name <> '')
);
