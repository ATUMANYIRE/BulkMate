\timing on
CREATE TEMP TABLE u AS SELECT id, row_number() over (order by id) AS n FROM users;
CREATE TEMP TABLE g AS SELECT id, status, row_number() over (order by id) AS n FROM buying_groups;
-- 8 commitments per group, distinct users within a group (uq_commitment_live)
INSERT INTO commitments (id, group_id, user_id, quantity, currency, status, created_at)
  SELECT gen_random_uuid(), g.id, u.id, 5, 'RWF',
         CASE WHEN g.status='OPEN' THEN 'ACTIVE' WHEN g.status='COMPLETED' THEN 'FULFILLED' WHEN g.status='PAYMENT_PENDING' THEN 'PAYMENT_PENDING' ELSE 'CANCELLED' END,
         now() - (g.n * k * interval '3 seconds')
  FROM g CROSS JOIN generate_series(1,8) k JOIN u ON u.n = ((g.n * 7 + k * 2503) % 20000) + 1;
INSERT INTO notifications (id, user_id, type, title, dedupe_key, read_at, created_at)
  SELECT gen_random_uuid(), u.id, 'GROUP_JOINED', 'Something happened', 'seed:'||u.n||':'||k, CASE WHEN k%4 <> 0 THEN now() END, now() - ((u.n + k) * interval '10 seconds')
  FROM u CROSS JOIN generate_series(1,25) k;
INSERT INTO outbox_events (id, event_type, aggregate_type, aggregate_id, payload, available_at, status, processed_at, created_at)
  SELECT gen_random_uuid(), 'EMAIL_SEND', 'Notification', n::text, '{}'::jsonb, now() - (n * interval '5 seconds'),
         CASE WHEN n%1000=0 THEN 'PENDING' WHEN n%5000=1 THEN 'RETRY' WHEN n%20000=2 THEN 'DEAD_LETTER' ELSE 'COMPLETED' END,
         CASE WHEN n%1000<>0 AND n%5000<>1 AND n%20000<>2 THEN now() - (n * interval '5 seconds') END, now() - (n * interval '5 seconds')
  FROM generate_series(1,300000) n;
ANALYZE;
SELECT 'groups', count(*) FROM buying_groups UNION ALL SELECT 'commitments', count(*) FROM commitments UNION ALL SELECT 'notifications', count(*) FROM notifications UNION ALL SELECT 'outbox', count(*) FROM outbox_events UNION ALL SELECT 'users', count(*) FROM users;
