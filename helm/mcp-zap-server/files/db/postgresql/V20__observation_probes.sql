-- A short-lived handshake between the two database logins, never a scan observation.
CREATE TABLE mcp_zap_observation_probes (
    challenge text PRIMARY KEY,
    instance_id text NOT NULL,
    session_id text NOT NULL,
    writer_role name NOT NULL,
    expires_at timestamptz NOT NULL
);
CREATE INDEX mcp_zap_probe_expiry_idx ON mcp_zap_observation_probes (expires_at);
REVOKE ALL ON TABLE mcp_zap_observation_probes FROM PUBLIC;
ALTER TABLE mcp_zap_observation_probes ENABLE ROW LEVEL SECURITY;

-- Called only by the two functions below. Recheck the writer at consumption in
-- case its registration or grants were revoked after publication. Table names
-- and regclass constants are bound in the migration schema at creation time.
CREATE FUNCTION mcp_zap_probe_login_allowed(p_login name, p_instance_id text, p_writer boolean, p_extra_jobs regclass DEFAULT NULL)
RETURNS boolean
LANGUAGE SQL STABLE
SET search_path = pg_catalog
BEGIN ATOMIC
    SELECT EXISTS (
        SELECT 1 FROM pg_roles r
        WHERE r.rolname = p_login AND r.rolcanlogin
          AND current_setting('role') IN ('none', SESSION_USER::text)
          AND has_table_privilege(r.oid, 'scan_engine_observations'::regclass, 'SELECT')
          AND has_function_privilege(r.oid, 'mcp_zap_observation_can_read(varchar)'::regprocedure, 'EXECUTE')
          AND (
              (p_writer AND EXISTS (SELECT 1 FROM scan_engine_observation_writers
                                   WHERE writer_role = p_login AND instance_id = p_instance_id)
                  AND NOT EXISTS (SELECT 1 FROM scan_engine_observation_readers WHERE reader_role = p_login)
                  AND has_table_privilege(r.oid, 'scan_engine_observations'::regclass, 'INSERT')
                  AND has_table_privilege(r.oid, 'scan_engine_observations'::regclass, 'UPDATE')
                  AND has_function_privilege(r.oid, 'mcp_zap_observation_writer_authorized(varchar)'::regprocedure, 'EXECUTE'))
              OR (NOT p_writer AND EXISTS (SELECT 1 FROM scan_engine_observation_readers WHERE reader_role = p_login))
          )
          -- ACL checks already include inherited rights. Also check roles available
          -- via SET ROLE, even when the login does not inherit their privileges.
          AND NOT EXISTS (
              SELECT 1 FROM pg_roles reachable
              WHERE pg_has_role(r.oid, reachable.oid, 'SET')
                AND (reachable.rolsuper OR reachable.rolbypassrls OR reachable.rolcreaterole
                     OR reachable.rolcreatedb OR reachable.rolreplication OR EXISTS (
                         SELECT 1 FROM (VALUES
                             ('scan_engine_observation_writers'::regclass),
                             ('scan_engine_observation_readers'::regclass),
                             (p_extra_jobs),
                             (CASE WHEN p_writer THEN 'scan_jobs'::regclass ELSE 'scan_engine_observations'::regclass END)
                         ) protected(target)
                         WHERE target IS NOT NULL AND (
                             has_any_column_privilege(reachable.oid, target, 'INSERT, UPDATE')
                             OR has_table_privilege(reachable.oid, target, 'DELETE, TRUNCATE, TRIGGER')
                         )
                     ))
          )
    );
END;

CREATE FUNCTION mcp_zap_publish_observation_probe(p_instance_id text, p_session_id text, p_challenge text)
RETURNS boolean
LANGUAGE SQL SECURITY DEFINER
SET search_path = pg_catalog
BEGIN ATOMIC
    WITH eligible AS (
        SELECT 1 WHERE mcp_zap_probe_login_allowed(SESSION_USER, p_instance_id, true)
          AND p_session_id ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
          AND p_challenge ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    ), expired AS (
        SELECT challenge FROM mcp_zap_observation_probes
        WHERE expires_at <= statement_timestamp() AND EXISTS (SELECT 1 FROM eligible)
        ORDER BY expires_at LIMIT 64 FOR UPDATE SKIP LOCKED
    ), purged AS (
        DELETE FROM mcp_zap_observation_probes p USING expired e WHERE p.challenge = e.challenge
    ), published AS (
        INSERT INTO mcp_zap_observation_probes (challenge, instance_id, session_id, writer_role, expires_at)
        SELECT p_challenge, p_instance_id, p_session_id, SESSION_USER, clock_timestamp() + interval '15 seconds'
        FROM eligible
        ON CONFLICT DO NOTHING RETURNING 1
    )
    SELECT EXISTS (SELECT 1 FROM published);
END;

-- MCP knows the configured queue table. Recheck the writer against that table
-- as well as the default, without trusting an identifier supplied by the writer.
CREATE FUNCTION mcp_zap_consume_observation_probe(
    p_instance_id text, p_session_id text, p_challenge text, p_jobs regclass DEFAULT 'scan_jobs'::regclass
)
RETURNS boolean
LANGUAGE SQL SECURITY DEFINER
SET search_path = pg_catalog
BEGIN ATOMIC
    WITH consumed AS (
        DELETE FROM mcp_zap_observation_probes p
        WHERE p.challenge = p_challenge AND p.instance_id = p_instance_id AND p.session_id = p_session_id
          AND mcp_zap_probe_login_allowed(SESSION_USER, p.instance_id, false)
          AND p_jobs IS NOT NULL AND mcp_zap_probe_login_allowed(p.writer_role, p.instance_id, true, p_jobs)
        RETURNING p.expires_at
    )
    -- Check the database clock after acquiring the row, including any lock wait.
    SELECT EXISTS (SELECT 1 FROM consumed WHERE expires_at > clock_timestamp());
END;

REVOKE ALL ON FUNCTION mcp_zap_probe_login_allowed(name, text, boolean, regclass),
    mcp_zap_publish_observation_probe(text, text, text),
    mcp_zap_consume_observation_probe(text, text, text, regclass) FROM PUBLIC;
