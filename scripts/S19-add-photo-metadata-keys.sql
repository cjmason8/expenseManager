-- Add photo-oriented metadata keys (safe to re-run).
--
-- RUN WITH psql:
--   PGPASSWORD=... psql -h localhost -p 5430 -U postgres -d expensemanager -v ON_ERROR_STOP=1 -f scripts/S19-add-photo-metadata-keys.sql

BEGIN;

INSERT INTO metadatakeys (id, name)
VALUES
	(nextval('metadatakeys_seq'), 'place'),
	(nextval('metadatakeys_seq'), 'name'),
	(nextval('metadatakeys_seq'), 'dateFrom'),
	(nextval('metadatakeys_seq'), 'dateTo')
ON CONFLICT (name) DO NOTHING;

-- person already seeded in S04

SELECT setval(
	'metadatakeys_seq',
	GREATEST(COALESCE((SELECT MAX(id) FROM metadatakeys), 1), 1)
);

COMMIT;
