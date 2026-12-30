-- Only the HTTP Spider provides a run-bound event that distinguishes a requested stop.
ALTER TABLE scan_engine_observations
    DROP CONSTRAINT scan_engine_observations_state_chk,
    ADD CONSTRAINT scan_engine_observations_state_chk
        CHECK (engine_state IN ('RUNNING', 'FINISHED', 'STOPPED_OUTCOME_UNKNOWN', 'MISSING')
            OR (engine_state = 'CANCELLED' AND component = 'spider'));
