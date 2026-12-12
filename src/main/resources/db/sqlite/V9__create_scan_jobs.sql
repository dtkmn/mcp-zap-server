CREATE TABLE scan_jobs (
    job_id TEXT PRIMARY KEY NOT NULL,
    job_type TEXT NOT NULL,
    parameters_json TEXT NOT NULL,
    status TEXT NOT NULL,
    attempt_count INTEGER NOT NULL,
    max_attempts INTEGER NOT NULL,
    requester_id TEXT NOT NULL,
    idempotency_key TEXT,
    zap_scan_id TEXT,
    last_error TEXT,
    created_at TEXT NOT NULL,
    started_at TEXT,
    completed_at TEXT,
    next_attempt_at TEXT,
    last_known_progress INTEGER NOT NULL,
    queue_position INTEGER NOT NULL,
    claim_owner_id TEXT,
    claim_fence_id TEXT,
    claim_heartbeat_at TEXT,
    claim_expires_at TEXT,
    busy_wait_started_at TEXT,
    busy_wait_count INTEGER NOT NULL,
    cancel_requested_at TEXT,
    cancel_deadline_at TEXT,
    cancel_next_attempt_at TEXT,
    cancel_attempt_count INTEGER NOT NULL,
    launch_attempt_json TEXT,
    updated_at TEXT NOT NULL,
    UNIQUE (requester_id, idempotency_key)
) STRICT;

CREATE INDEX scan_jobs_status_queue ON scan_jobs (status, queue_position);

CREATE TABLE metadata (
    name TEXT PRIMARY KEY,
    value TEXT NOT NULL
) STRICT;

-- The controller records this database ID in its lock file to detect a replaced database.
INSERT INTO metadata (name, value) VALUES ('database_id', '${databaseId}');
