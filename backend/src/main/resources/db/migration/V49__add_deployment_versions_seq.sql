-- "Newest version" must not depend on the wall clock: a number the database assigns on insert.
-- Existing rows are numbered by creation time (id as the tie-breaker), then the identity continues after them.
ALTER TABLE deployment_versions ADD COLUMN seq BIGINT;

UPDATE deployment_versions v SET seq = n.seq
  FROM (SELECT id, row_number() OVER (ORDER BY created_at, id) AS seq FROM deployment_versions) n
 WHERE v.id = n.id;

ALTER TABLE deployment_versions ALTER COLUMN seq SET NOT NULL;
ALTER TABLE deployment_versions ALTER COLUMN seq ADD GENERATED ALWAYS AS IDENTITY;
SELECT setval(pg_get_serial_sequence('deployment_versions', 'seq'), coalesce(max(seq), 0) + 1, false)
  FROM deployment_versions;
ALTER TABLE deployment_versions ADD CONSTRAINT deployment_versions_seq_key UNIQUE (seq);

DROP INDEX idx_deployment_versions_deployment_id;
CREATE INDEX idx_deployment_versions_deployment_id ON deployment_versions (deployment_id, seq DESC);
