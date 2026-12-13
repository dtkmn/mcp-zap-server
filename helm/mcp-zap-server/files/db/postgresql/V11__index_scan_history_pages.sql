CREATE INDEX scan_jobs_history_idx
    ON scan_jobs (requester_id, COALESCE(completed_at, started_at, created_at) DESC, job_id DESC);

CREATE INDEX scan_history_entries_page_idx
    ON scan_history_entries (workspace_id, recorded_at DESC, ledger_id DESC);
DROP INDEX IF EXISTS scan_history_entries_workspace_idx;
