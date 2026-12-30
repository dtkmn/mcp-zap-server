-- Preserve older rows without inventing a destination or an acceptance receipt.
ALTER TABLE scan_jobs ADD COLUMN routing_intent_json TEXT;
