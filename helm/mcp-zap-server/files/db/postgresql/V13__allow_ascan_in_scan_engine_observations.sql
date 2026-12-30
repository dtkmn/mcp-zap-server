-- Extend companion engine observations to support Active Scan ('ascan') alongside crawls,
-- keeping the same fail-closed RLS policies, trigger authority, and 5-tuple identity invariants.

ALTER TABLE scan_engine_observations
    DROP CONSTRAINT IF EXISTS scan_engine_observations_component_chk,
    ADD CONSTRAINT scan_engine_observations_component_chk
        CHECK (component IN ('spider', 'clientSpider', 'ajaxSpider', 'ascan'));

ALTER TABLE scan_engine_observations
    DROP CONSTRAINT IF EXISTS scan_engine_observations_native_id_chk,
    ADD CONSTRAINT scan_engine_observations_native_id_chk
        CHECK (
            (component = 'ajaxSpider' AND native_scan_id IS NULL AND progress_percent IS NULL)
            OR (component IN ('spider', 'clientSpider', 'ascan') AND native_scan_id IS NOT NULL)
        );
