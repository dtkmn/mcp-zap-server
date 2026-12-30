-- By V19 even a fresh schema contains every earlier application table. Capture
-- the distinction before this migration batch, including upgrades of empty apps.
-- A partial migration or overlapping installer can only turn the default off.
DO $origin$
BEGIN
    IF to_regclass(format('%I.mcp_zap_report_policy', current_schema())) IS NOT NULL THEN
        RETURN;
    END IF;
    PERFORM pg_advisory_xact_lock(hashtext(current_schema()), hashtext('mcp_zap_report_origin'));
    IF to_regclass(format('%I.mcp_zap_report_policy', current_schema())) IS NOT NULL THEN
        RETURN;
    END IF;

    CREATE TABLE IF NOT EXISTS mcp_zap_report_origin (
        singleton boolean PRIMARY KEY CHECK (singleton),
        fresh boolean NOT NULL
    );
    REVOKE ALL ON TABLE mcp_zap_report_origin FROM PUBLIC;
    INSERT INTO mcp_zap_report_origin (singleton, fresh)
    SELECT true, NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
          AND c.relname NOT IN ('flyway_schema_history', 'mcp_zap_report_origin')
    )
    ON CONFLICT (singleton) DO UPDATE
        SET fresh = mcp_zap_report_origin.fresh AND EXCLUDED.fresh;
END;
$origin$;
