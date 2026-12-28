-- BHM-1 performance (evidence in docs/PERFORMANCE.md). With 50,000 groups the default public group list
--   WHERE status <> 'DRAFT' ORDER BY created_at DESC LIMIT 20
-- was a sequential scan plus top-N sort (79 ms, and growing with the table); with this index it is an index scan (0.14 ms).
-- Forward-only. On a large existing database, build it first without blocking writes (it cannot run inside Flyway's transaction):
--   CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_groups_created ON buying_groups (created_at DESC);
-- and this statement then becomes a no-op.
CREATE INDEX IF NOT EXISTS ix_groups_created ON buying_groups (created_at DESC);
