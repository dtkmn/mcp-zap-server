-- The existing integer stores both missing progress and an observed zero as 0.
-- Preserve older rows. Only an explicit measurement can disambiguate their zero.
ALTER TABLE scan_jobs ADD COLUMN zero_progress_measured BOOLEAN NOT NULL DEFAULT FALSE;
