CREATE TABLE scan_history_entries (
    ledger_id TEXT PRIMARY KEY NOT NULL,
    recorded_at TEXT NOT NULL,
    evidence_type TEXT NOT NULL,
    operation_kind TEXT NOT NULL,
    status TEXT NOT NULL,
    engine_id TEXT NOT NULL,
    target_kind TEXT,
    target_url TEXT,
    target_display_name TEXT,
    execution_mode TEXT,
    backend_reference TEXT,
    artifact_id TEXT,
    artifact_type TEXT,
    artifact_location TEXT,
    media_type TEXT,
    client_id TEXT,
    workspace_id TEXT,
    metadata_json TEXT NOT NULL DEFAULT '{}'
) STRICT;

CREATE INDEX scan_history_entries_recorded_at_idx
    ON scan_history_entries (recorded_at DESC, ledger_id DESC);

CREATE INDEX scan_history_entries_type_status_idx
    ON scan_history_entries (lower(evidence_type), lower(status), recorded_at DESC, ledger_id DESC);

CREATE INDEX scan_history_entries_workspace_idx
    ON scan_history_entries (workspace_id, recorded_at DESC, ledger_id DESC);
