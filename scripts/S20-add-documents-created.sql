-- Add created timestamp for ordering recent uploads (safe to re-run).
--
-- RUN WITH psql:
--   PGPASSWORD=... psql -h localhost -p 5430 -U postgres -d expensemanager -v ON_ERROR_STOP=1 -f scripts/S20-add-documents-created.sql

BEGIN;

ALTER TABLE documents
	ADD COLUMN IF NOT EXISTS created timestamp without time zone;

UPDATE documents
SET created = NOW()
WHERE created IS NULL;

ALTER TABLE documents
	ALTER COLUMN created SET DEFAULT NOW();

COMMIT;
