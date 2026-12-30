-- Add-on-published engine progress observations, isolated from scan_jobs control/claim state,
-- with PostgreSQL-enforced fail-closed writer and reader authority bound to SESSION_USER logins.

CREATE TABLE IF NOT EXISTS scan_engine_observation_writers (
    writer_role VARCHAR(128) PRIMARY KEY,
    instance_id VARCHAR(64) NOT NULL,
    CONSTRAINT scan_engine_observation_writers_instance_uuid_chk
        CHECK (instance_id ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$')
);

CREATE TABLE IF NOT EXISTS scan_engine_observation_readers (
    reader_role VARCHAR(128) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS scan_engine_observations (
    instance_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    observation_run_id VARCHAR(64) NOT NULL,
    component VARCHAR(32) NOT NULL,
    native_scan_id VARCHAR(128),
    engine_state VARCHAR(32) NOT NULL,
    progress_percent INTEGER,
    activity_count INTEGER,
    observed_seq BIGINT NOT NULL,
    source_observed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    db_recorded_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    recorded_by_role VARCHAR(128) NOT NULL DEFAULT SESSION_USER,
    PRIMARY KEY (instance_id, session_id, observation_run_id),
    CONSTRAINT scan_engine_observations_instance_uuid_chk
        CHECK (instance_id ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),
    CONSTRAINT scan_engine_observations_session_uuid_chk
        CHECK (session_id ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),
    CONSTRAINT scan_engine_observations_run_uuid_chk
        CHECK (observation_run_id ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),
    CONSTRAINT scan_engine_observations_component_chk
        CHECK (component IN ('spider', 'clientSpider', 'ajaxSpider')),
    CONSTRAINT scan_engine_observations_state_chk
        CHECK (engine_state IN ('RUNNING', 'FINISHED', 'STOPPED_OUTCOME_UNKNOWN', 'MISSING')),
    CONSTRAINT scan_engine_observations_progress_chk
        CHECK (progress_percent IS NULL OR (progress_percent >= 0 AND progress_percent <= 100)),
    CONSTRAINT scan_engine_observations_activity_chk
        CHECK (activity_count IS NULL OR activity_count >= 0),
    CONSTRAINT scan_engine_observations_seq_chk
        CHECK (observed_seq > 0),
    CONSTRAINT scan_engine_observations_native_id_chk
        CHECK (
            (component = 'ajaxSpider' AND native_scan_id IS NULL AND progress_percent IS NULL)
            OR (component IN ('spider', 'clientSpider') AND native_scan_id IS NOT NULL)
        )
);

CREATE INDEX IF NOT EXISTS scan_engine_observations_run_id_idx
    ON scan_engine_observations (observation_run_id);

-- Security-definer authority checks bound to table OIDs at creation time (immune to search_path changes).
-- Uses SESSION_USER (never CURRENT_USER, which is the function owner inside SECURITY DEFINER) so each
-- dedicated JDBC login is checked explicitly and fails closed when unregistered or revoked.
CREATE OR REPLACE FUNCTION mcp_zap_observation_writer_authorized(p_instance_id VARCHAR)
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = pg_catalog
BEGIN ATOMIC
    SELECT EXISTS (
        SELECT 1
        FROM scan_engine_observation_writers w
        WHERE w.writer_role = SESSION_USER
          AND w.instance_id = p_instance_id
    );
END;

CREATE OR REPLACE FUNCTION mcp_zap_observation_can_read(p_instance_id VARCHAR)
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
SECURITY DEFINER
SET search_path = pg_catalog
BEGIN ATOMIC
    SELECT EXISTS (
        SELECT 1
        FROM scan_engine_observation_readers r
        WHERE r.reader_role = SESSION_USER
    )
    OR EXISTS (
        SELECT 1
        FROM scan_engine_observation_writers w
        WHERE w.writer_role = SESSION_USER
          AND w.instance_id = p_instance_id
    );
END;

CREATE OR REPLACE FUNCTION mcp_zap_enforce_observation_writer_authority()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF NOT mcp_zap_observation_writer_authorized(NEW.instance_id) THEN
        RAISE EXCEPTION 'Writer login % is not authorized to publish observations for ZAP instance %',
            SESSION_USER, NEW.instance_id
            USING ERRCODE = '42501';
    END IF;
    NEW.recorded_by_role := SESSION_USER;
    NEW.db_recorded_at := CURRENT_TIMESTAMP;
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS scan_engine_observations_writer_authority_trg ON scan_engine_observations;
CREATE TRIGGER scan_engine_observations_writer_authority_trg
    BEFORE INSERT OR UPDATE ON scan_engine_observations
    FOR EACH ROW
    EXECUTE FUNCTION mcp_zap_enforce_observation_writer_authority();

ALTER TABLE scan_engine_observations ENABLE ROW LEVEL SECURITY;
ALTER TABLE scan_engine_observations FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS scan_engine_observations_select_policy ON scan_engine_observations;
CREATE POLICY scan_engine_observations_select_policy
    ON scan_engine_observations
    FOR SELECT
    USING (mcp_zap_observation_can_read(instance_id));

DROP POLICY IF EXISTS scan_engine_observations_insert_policy ON scan_engine_observations;
CREATE POLICY scan_engine_observations_insert_policy
    ON scan_engine_observations
    FOR INSERT
    WITH CHECK (
        mcp_zap_observation_writer_authorized(instance_id)
        AND recorded_by_role = SESSION_USER
    );

DROP POLICY IF EXISTS scan_engine_observations_update_policy ON scan_engine_observations;
CREATE POLICY scan_engine_observations_update_policy
    ON scan_engine_observations
    FOR UPDATE
    USING (mcp_zap_observation_writer_authorized(instance_id))
    WITH CHECK (
        mcp_zap_observation_writer_authorized(instance_id)
        AND recorded_by_role = SESSION_USER
    );
