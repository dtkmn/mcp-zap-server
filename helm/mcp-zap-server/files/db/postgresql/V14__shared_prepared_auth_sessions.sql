-- Only the MCP runtime needs access. Never store credentials or serialized provider state.
CREATE TABLE prepared_auth_sessions (
    auth_session_id UUID PRIMARY KEY,
    requester_id TEXT NOT NULL CHECK (btrim(requester_id) <> ''),
    workspace_id TEXT NOT NULL CHECK (btrim(workspace_id) <> ''),
    profile_id VARCHAR(64) NOT NULL,
    profile_fingerprint VARCHAR(64) NOT NULL,
    auth_kind TEXT NOT NULL CHECK (auth_kind IN ('form', 'browser', 'bearer', 'api-key')),
    authorized_origin TEXT NOT NULL,
    verification_path TEXT,
    instance_id UUID,
    session_id UUID,
    context_id TEXT,
    user_id TEXT,
    prepared_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    expires_at TIMESTAMPTZ NOT NULL,
    CHECK (expires_at > prepared_at),
    CHECK ((auth_kind = 'browser') = (verification_path IS NOT NULL)),
    CHECK (verification_path IS NULL OR verification_path = '' OR verification_path ~ '^/[^?#;]*$'),
    CHECK (
        (auth_kind IN ('form', 'browser') AND instance_id IS NOT NULL AND session_id IS NOT NULL
            AND context_id IS NOT NULL AND context_id ~ '^[0-9]+$'
            AND user_id IS NOT NULL AND user_id ~ '^[0-9]+$')
        OR (auth_kind IN ('bearer', 'api-key') AND instance_id IS NULL AND session_id IS NULL
            AND context_id IS NULL AND user_id IS NULL)
    )
);

CREATE INDEX prepared_auth_sessions_expiry_idx ON prepared_auth_sessions (expires_at);
REVOKE ALL ON TABLE prepared_auth_sessions FROM PUBLIC;
