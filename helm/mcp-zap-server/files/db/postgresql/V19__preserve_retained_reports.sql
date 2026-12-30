-- One policy and byte reservation per installation. Until MCP has applied the
-- operator's settings, even a new installation cannot accept a report.
SELECT pg_advisory_xact_lock(hashtext(current_schema()), hashtext('mcp_zap_report_origin'));

CREATE TABLE mcp_zap_report_policy (
    singleton boolean PRIMARY KEY CHECK (singleton),
    fresh_install boolean NOT NULL,
    enabled boolean,
    retention_days integer NOT NULL DEFAULT 7 CHECK (retention_days BETWEEN 1 AND 36500),
    budget_bytes bigint NOT NULL DEFAULT 1073741824 CHECK (budget_bytes > 0),
    used_bytes bigint NOT NULL DEFAULT 0 CHECK (used_bytes >= 0),
    warning_pending boolean NOT NULL DEFAULT false
);

-- A missing callback (e.g. manually applied SQL) is never proof of a fresh install.
DO $origin$
DECLARE
    fresh_schema boolean := false;
BEGIN
    IF to_regclass(format('%I.mcp_zap_report_origin', current_schema())) IS NOT NULL THEN
        SELECT fresh INTO fresh_schema FROM mcp_zap_report_origin WHERE singleton;
        DROP TABLE mcp_zap_report_origin;
    END IF;
    INSERT INTO mcp_zap_report_policy (singleton, fresh_install)
    VALUES (true, coalesce(fresh_schema, false));
END;
$origin$;

-- Save the crossing in the same transaction as the usage or budget change.
-- A retry after a lost acknowledgement must neither lose nor repeat a warning.
CREATE FUNCTION mcp_zap_report_budget_changed() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog
AS $crossing$
BEGIN
    IF NEW.used_bytes < NEW.budget_bytes * 0.8 THEN
        NEW.warning_pending := false;
    ELSIF OLD.used_bytes < OLD.budget_bytes * 0.8 THEN
        NEW.warning_pending := true;
    END IF;
    RETURN NEW;
END;
$crossing$;

CREATE TRIGGER mcp_zap_report_warning
    BEFORE UPDATE OF used_bytes, budget_bytes ON mcp_zap_report_policy
    FOR EACH ROW EXECUTE FUNCTION mcp_zap_report_budget_changed();

CREATE FUNCTION mcp_zap_take_report_warning() RETURNS boolean
LANGUAGE SQL SECURITY DEFINER
SET search_path = pg_catalog
BEGIN ATOMIC
    WITH claimed AS (
        UPDATE mcp_zap_report_policy SET warning_pending = false
        WHERE singleton AND warning_pending RETURNING 1
    )
    SELECT EXISTS (SELECT 1 FROM claimed);
END;

-- The matching engine observation is evidence, not a cascading lifetime.
-- The immutable run key remains reserved even after its payload is removed.
CREATE TABLE mcp_zap_report_entries (
    instance_id text NOT NULL,
    session_id text NOT NULL,
    observation_run_id text NOT NULL,
    native_scan_id text NOT NULL,
    recorded_by_role text NOT NULL,
    state text NOT NULL CHECK (state IN ('SAVED', 'EXPIRED', 'FAILED', 'TOO_LARGE', 'BUDGET_EXCEEDED')),
    payload bytea,
    sha256 text GENERATED ALWAYS AS (encode(pg_catalog.sha256(payload), 'hex')) STORED,
    payload_bytes integer NOT NULL CHECK (payload_bytes BETWEEN 0 AND 52428800),
    saved_at timestamptz,
    expires_at timestamptz,
    PRIMARY KEY (instance_id, session_id, observation_run_id),
    CHECK ((state = 'SAVED') = (payload IS NOT NULL)),
    CHECK (payload IS NULL OR octet_length(payload) = payload_bytes),
    CHECK ((state IN ('SAVED', 'EXPIRED')) = (payload_bytes > 0)),
    CHECK ((payload_bytes > 0) = (saved_at IS NOT NULL)),
    CHECK ((payload_bytes > 0) = (expires_at IS NOT NULL)),
    CHECK (expires_at > saved_at)
);
-- Keep large bytea values uncompressed so PostgreSQL can fetch just a page.
ALTER TABLE mcp_zap_report_entries ALTER COLUMN payload SET STORAGE EXTERNAL;
CREATE INDEX mcp_zap_report_expiry_idx ON mcp_zap_report_entries (expires_at)
    WHERE state = 'SAVED';

-- Never expose expired bytes between purges, including after a database restore.
-- A metadata-only projection does not need to fetch the payload.
CREATE VIEW mcp_zap_reports AS
SELECT instance_id, session_id, observation_run_id, native_scan_id, recorded_by_role,
       CASE WHEN state = 'SAVED' AND expires_at <= statement_timestamp() THEN 'EXPIRED' ELSE state END AS state,
       CASE WHEN expires_at > statement_timestamp() THEN payload END AS payload,
       CASE WHEN expires_at > statement_timestamp() THEN sha256 END AS sha256,
       saved_at, expires_at
FROM mcp_zap_report_entries;

REVOKE ALL ON TABLE mcp_zap_report_policy, mcp_zap_report_entries, mcp_zap_reports FROM PUBLIC;

CREATE FUNCTION mcp_zap_report_saving() RETURNS boolean
LANGUAGE SQL STABLE SECURITY DEFINER
SET search_path = pg_catalog
BEGIN ATOMIC
    SELECT coalesce(enabled, false) FROM mcp_zap_report_policy WHERE singleton;
END;

-- Unset settings inherit the last effective values. A restart with no override
-- must not silently undo an operator's opt-out or change existing expiry dates.
CREATE FUNCTION mcp_zap_configure_reports(p_enabled boolean, p_retention_days integer, p_budget_bytes bigint)
RETURNS boolean
LANGUAGE SQL SECURITY DEFINER
SET search_path = pg_catalog
BEGIN ATOMIC
    UPDATE mcp_zap_report_policy SET
        enabled = coalesce(p_enabled, enabled, fresh_install),
        retention_days = coalesce(p_retention_days, retention_days),
        budget_bytes = coalesce(p_budget_bytes, budget_bytes)
    WHERE singleton RETURNING enabled;
END;

CREATE FUNCTION mcp_zap_purge_reports() RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog
AS $purge$
DECLARE
    cutoff timestamptz;
    retired integer;
    released bigint;
BEGIN
    -- All admissions and purges take this row lock first, including when
    -- automatic saving is disabled. Only reclaim the bytes we actually retired.
    PERFORM 1 FROM mcp_zap_report_policy WHERE singleton FOR UPDATE;
    cutoff := clock_timestamp();
    WITH expired AS (
        UPDATE mcp_zap_report_entries
        SET state = 'EXPIRED', payload = NULL
        WHERE state = 'SAVED' AND expires_at <= cutoff
        RETURNING payload_bytes
    )
    SELECT count(*), sum(payload_bytes) INTO retired, released FROM expired;
    IF retired > 0 THEN
        UPDATE mcp_zap_report_policy SET used_bytes = used_bytes - released WHERE singleton;
    END IF;
    RETURN retired;
END;
$purge$;

CREATE FUNCTION mcp_zap_preserve_report(
    p_instance_id text, p_session_id text, p_observation_run_id text,
    p_native_scan_id text, p_payload bytea, p_failure text
) RETURNS text
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog
AS $save$
DECLARE
    observed record;
    policy record;
    previous record;
    admitted_at timestamptz;
    decision text := p_failure;
    bytes integer := 0;
BEGIN
    IF (p_payload IS NULL) = (p_failure IS NULL) OR octet_length(p_payload) = 0
       OR p_failure NOT IN ('FAILED', 'TOO_LARGE') OR btrim(p_native_scan_id) = '' THEN
        RETURN 'INVALID';
    END IF;

    -- Lock the exact source and binding so neither can change before commit.
    -- SESSION_USER remains the original JDBC login under SECURITY DEFINER.
    SELECT o.source_observed_at, o.db_recorded_at INTO observed
    FROM scan_engine_observations o
    JOIN scan_engine_observation_writers w ON w.instance_id = o.instance_id
                                         AND w.writer_role = o.recorded_by_role
    WHERE o.instance_id = p_instance_id AND o.session_id = p_session_id
      AND o.observation_run_id = p_observation_run_id AND o.native_scan_id = p_native_scan_id
      AND o.component = 'ascan' AND o.engine_state = 'FINISHED'
      AND w.writer_role = SESSION_USER
    FOR SHARE OF o, w;
    IF NOT FOUND THEN
        RETURN 'UNVERIFIED';
    END IF;

    -- Purge also serializes the installation-wide reservation and warning.
    PERFORM mcp_zap_purge_reports();
    SELECT * INTO STRICT policy FROM mcp_zap_report_policy WHERE singleton;
    IF policy.enabled IS NOT TRUE THEN
        RETURN 'DISABLED';
    END IF;

    SELECT state, recorded_by_role, native_scan_id, sha256 INTO previous
    FROM mcp_zap_report_entries
    WHERE instance_id = p_instance_id AND session_id = p_session_id
      AND observation_run_id = p_observation_run_id;
    IF FOUND THEN
        IF previous.recorded_by_role <> SESSION_USER OR previous.native_scan_id <> p_native_scan_id THEN
            RETURN 'CONFLICT';
        ELSIF previous.state = 'EXPIRED' THEN
            RETURN 'EXPIRED';
        ELSIF previous.state = 'SAVED' AND previous.sha256 = encode(pg_catalog.sha256(p_payload), 'hex') THEN
            RETURN 'SAVED';
        ELSIF previous.state = p_failure THEN
            RETURN previous.state;
        END IF;
        RETURN 'CONFLICT';
    END IF;

    admitted_at := clock_timestamp();
    IF observed.source_observed_at NOT BETWEEN admitted_at - interval '5 minutes' AND admitted_at + interval '5 seconds'
       OR observed.db_recorded_at NOT BETWEEN admitted_at - interval '5 minutes' AND admitted_at THEN
        RETURN 'UNVERIFIED';
    END IF;

    IF p_payload IS NOT NULL THEN
        IF octet_length(p_payload) > 52428800 THEN
            decision := 'TOO_LARGE';
        ELSIF policy.used_bytes > policy.budget_bytes - octet_length(p_payload) THEN
            decision := 'BUDGET_EXCEEDED';
        ELSE
            decision := 'SAVED';
            bytes := octet_length(p_payload);
            UPDATE mcp_zap_report_policy SET used_bytes = used_bytes + bytes WHERE singleton;
        END IF;
    END IF;

    INSERT INTO mcp_zap_report_entries
        (instance_id, session_id, observation_run_id, native_scan_id, recorded_by_role,
         state, payload, payload_bytes, saved_at, expires_at)
    VALUES (p_instance_id, p_session_id, p_observation_run_id, p_native_scan_id, SESSION_USER,
            decision, CASE WHEN bytes > 0 THEN p_payload END, bytes,
            CASE WHEN bytes > 0 THEN admitted_at END,
            CASE WHEN bytes > 0 THEN admitted_at + interval '24 hours' * policy.retention_days END);
    RETURN decision;
END;
$save$;

-- The SQL-standard bodies above bind table OIDs at creation. PL/pgSQL resolves
-- relations at use time, so pin the actual migration schema and put pg_temp last.
DO $pin$
BEGIN
    EXECUTE format('ALTER FUNCTION mcp_zap_purge_reports() SET search_path TO pg_catalog, %I, pg_temp',
                   current_schema());
    EXECUTE format('ALTER FUNCTION mcp_zap_preserve_report(text,text,text,text,bytea,text) SET search_path TO pg_catalog, %I, pg_temp',
                   current_schema());
END;
$pin$;

REVOKE ALL ON FUNCTION mcp_zap_report_saving(), mcp_zap_configure_reports(boolean, integer, bigint),
    mcp_zap_report_budget_changed(), mcp_zap_take_report_warning(),
    mcp_zap_purge_reports(), mcp_zap_preserve_report(text, text, text, text, bytea, text) FROM PUBLIC;
