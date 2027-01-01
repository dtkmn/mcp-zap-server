-- A container restart may settle observations from its exact predecessor in the same Pod.
-- Older observations and installations without a Pod identity cannot provide this proof.
ALTER TABLE scan_engine_observations
    ADD COLUMN pod_uid uuid,
    ADD COLUMN boot_id uuid,
    ADD COLUMN interrupted_by_boot_id uuid,
    ADD CONSTRAINT scan_engine_observations_origin_chk
        CHECK ((pod_uid IS NULL) = (boot_id IS NULL)),
    DROP CONSTRAINT scan_engine_observations_state_chk,
    ADD CONSTRAINT scan_engine_observations_state_chk CHECK (
        (interrupted_by_boot_id IS NULL AND (
            engine_state IN ('RUNNING', 'FINISHED', 'STOPPED_OUTCOME_UNKNOWN', 'MISSING')
            OR (engine_state = 'CANCELLED' AND component = 'spider')))
        OR (engine_state = 'INTERRUPTED' AND boot_id IS NOT NULL AND interrupted_by_boot_id IS NOT NULL
            AND interrupted_by_boot_id <> boot_id)
    );

CREATE INDEX scan_engine_observations_predecessor_idx
    ON scan_engine_observations (instance_id, pod_uid, boot_id)
    WHERE boot_id IS NOT NULL AND engine_state IN ('RUNNING', 'MISSING');

-- Runs after the V12 writer-authority trigger, under the same row-level security policies.
CREATE FUNCTION mcp_zap_guard_observation_origin() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.engine_state = 'INTERRUPTED' THEN
            RAISE EXCEPTION 'An interruption requires a prior observation' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF NEW.pod_uid IS DISTINCT FROM OLD.pod_uid OR NEW.boot_id IS DISTINCT FROM OLD.boot_id THEN
        RAISE EXCEPTION 'Observation origin is immutable' USING ERRCODE = '23514';
    END IF;
    IF OLD.boot_id IS NULL THEN
        RETURN NEW;
    END IF;
    IF OLD.recorded_by_role <> SESSION_USER
        OR (NEW.instance_id, NEW.session_id, NEW.observation_run_id, NEW.component, NEW.native_scan_id)
           IS DISTINCT FROM (OLD.instance_id, OLD.session_id, OLD.observation_run_id, OLD.component, OLD.native_scan_id)
        OR OLD.engine_state NOT IN ('RUNNING', 'MISSING')
        OR (OLD.engine_state = 'MISSING' AND NEW.engine_state <> 'INTERRUPTED') THEN
        RAISE EXCEPTION 'Observation identity or outcome cannot be replaced' USING ERRCODE = '23514';
    END IF;

    IF NEW.engine_state = 'INTERRUPTED' THEN
        NEW.progress_percent := OLD.progress_percent;
        NEW.activity_count := OLD.activity_count;
        NEW.observed_seq := OLD.observed_seq + 1;
        NEW.db_recorded_at := greatest(clock_timestamp(), OLD.db_recorded_at + interval '1 microsecond');
        NEW.source_observed_at := greatest(NEW.db_recorded_at, OLD.source_observed_at + interval '1 microsecond');
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER scan_engine_observations_writer_origin_trg
    BEFORE INSERT OR UPDATE ON scan_engine_observations
    FOR EACH ROW EXECUTE FUNCTION mcp_zap_guard_observation_origin();
