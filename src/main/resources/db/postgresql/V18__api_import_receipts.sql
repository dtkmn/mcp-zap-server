-- Store only ownership and outcome metadata. API definitions and diagnostics stay out of receipts.
CREATE TABLE api_import_receipts (
    receipt_id UUID PRIMARY KEY,
    requester_id TEXT NOT NULL CHECK (requester_id ~ '[^[:space:]]'),
    workspace_id TEXT NOT NULL CHECK (workspace_id ~ '[^[:space:]]'),
    definition_type TEXT NOT NULL CHECK (definition_type IN ('openapi', 'graphql', 'soap')),
    source_kind TEXT NOT NULL CHECK (source_kind IN ('url', 'file', 'content')),
    outcome TEXT NOT NULL DEFAULT 'PENDING' CHECK (outcome IN (
        'PENDING', 'PROCESSING', 'COMPLETED', 'COMPLETED_WITH_WARNINGS', 'FAILED', 'OUTCOME_UNKNOWN'
    )),
    instance_id UUID,
    session_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    CHECK (source_kind <> 'content' OR definition_type = 'openapi'),
    CHECK ((instance_id IS NULL) = (session_id IS NULL)),
    CHECK (outcome <> 'PENDING' OR instance_id IS NULL),
    CHECK (updated_at >= created_at)
);

REVOKE ALL ON TABLE api_import_receipts FROM PUBLIC;
