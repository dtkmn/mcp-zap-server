-- SQLite can seek on a (column, id) cursor but scans past earlier keys for (expression, id).
ALTER TABLE scan_jobs ADD COLUMN history_time TEXT
    GENERATED ALWAYS AS (COALESCE(completed_at, started_at, created_at)) VIRTUAL;

CREATE INDEX scan_jobs_history_idx
    ON scan_jobs (requester_id, history_time DESC, job_id DESC);
