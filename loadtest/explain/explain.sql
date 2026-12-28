\set uid `docker exec bulkmate-explain-pg psql -U postgres -d bulk -At -c "select user_id from commitments group by user_id order by count(*) desc limit 1" 2>/dev/null`
\echo === Q1 group list: default sort, public, page 20
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT * FROM buying_groups WHERE status <> 'DRAFT' ORDER BY created_at DESC, id LIMIT 20;
\echo === Q2 group list: status=OPEN order by deadline
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT * FROM buying_groups WHERE status = 'OPEN' ORDER BY deadline LIMIT 20;
\echo === Q3 group list: title search
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT * FROM buying_groups WHERE status <> 'DRAFT' AND lower(title) LIKE '%sugar%' ORDER BY created_at DESC LIMIT 20;
\echo === Q3b group list count query for page
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT count(*) FROM buying_groups WHERE status <> 'DRAFT';
\echo === Q4 my commitments
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT * FROM commitments WHERE user_id = :'uid' ORDER BY created_at DESC LIMIT 20;
\echo === Q5 notifications page + unread count
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT * FROM notifications WHERE user_id = :'uid' ORDER BY created_at DESC LIMIT 20;
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT count(*) FROM notifications WHERE user_id = :'uid' AND read_at IS NULL;
\echo === Q6 outbox claim (select part)
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT id, status FROM outbox_events WHERE (status IN ('PENDING','RETRY') AND available_at <= now()) OR (status = 'PROCESSING' AND lease_expires_at <= now()) ORDER BY available_at, created_at LIMIT 20 FOR UPDATE SKIP LOCKED;
\echo === Q6b outbox stats
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT status, count(*), min(created_at) FROM outbox_events GROUP BY status;
\echo === Q7 scheduler: deadline due
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT id FROM buying_groups WHERE status IN ('OPEN','TARGET_REACHED') AND deadline <= now() ORDER BY deadline;
\echo === Q7b scheduler: payment deadline
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT id FROM buying_groups WHERE status = 'PAYMENT_PENDING' AND ((recovery_state IS NULL OR recovery_state = 'WAITING') AND payment_deadline <= now() OR recovery_state = 'AWAITING_CONSENT' AND recovery_deadline <= now()) ORDER BY payment_deadline;
\echo === Q8 analytics: participants distinct
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT count(DISTINCT user_id) FROM commitments WHERE status IN ('ACTIVE','LOCKED','PAYMENT_PENDING','PAID','FULFILLED');
\echo === Q8b analytics: groups by status
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT status, count(*) FROM buying_groups GROUP BY status;
\echo === Q8c analytics: committed in open groups
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT COALESCE(SUM(committed_quantity),0) FROM buying_groups WHERE status IN ('OPEN','TARGET_REACHED');
\echo === Q8d analytics: popular categories
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT c.id, c.name, count(g.id) AS groups FROM buying_groups g JOIN product_variants v ON v.id = g.variant_id JOIN products p ON p.id = v.product_id JOIN categories c ON c.id = p.category_id WHERE g.status <> 'DRAFT' GROUP BY c.id, c.name ORDER BY groups DESC LIMIT 10;
