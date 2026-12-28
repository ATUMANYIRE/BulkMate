\echo === R1 reconcile: missing receipts
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT t.id, t.intent_id FROM payment_transactions t JOIN payment_intents i ON i.id = t.intent_id WHERE t.status IN ('SUCCEEDED','REJECTED') AND NOT EXISTS (SELECT 1 FROM ledger_journals j WHERE j.payment_transaction_id = t.id AND j.kind = 'PAYMENT_RECEIPT') ORDER BY t.created_at LIMIT 200;
\echo === R2 reconcile: imbalance sweep
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT journal_id, SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END) AS diff FROM ledger_entries GROUP BY journal_id HAVING SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END) <> 0 LIMIT 200;
\echo === R3 reconcile: balances
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT e.account_code, a.type, e.currency, SUM(CASE WHEN e.direction='D' THEN e.amount ELSE -e.amount END) FROM ledger_entries e JOIN ledger_accounts a ON a.code = e.account_code GROUP BY e.account_code, a.type, e.currency;
\echo === R4 payment poll candidates
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT * FROM payment_intents i WHERE i.status IN ('PENDING','PROCESSING','FAILED','REQUIRES_PAYMENT') AND i.provider_reference IS NOT NULL AND i.created_at <= now() - interval '10 minutes' AND i.created_at > '2000-01-01' ORDER BY i.created_at, i.id LIMIT 100;
\echo === R5 journals by group
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) SELECT * FROM ledger_journals WHERE group_id = (SELECT group_id FROM payment_intents LIMIT 1) ORDER BY posted_at DESC LIMIT 50;
