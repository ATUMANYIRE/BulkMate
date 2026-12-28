\timing on
SET session_replication_role = replica;   -- throwaway database: skip ledger triggers while bulk loading
INSERT INTO payment_intents (id, commitment_id, group_id, user_id, provider_code, amount, currency, status, idempotency_key, expires_at, simulated, provider_reference, created_at)
  SELECT gen_random_uuid(), c.id, c.group_id, c.user_id, 'MTN_MOMO', 5000, 'RWF',
         CASE WHEN n%100=0 THEN 'PENDING' WHEN n%100=1 THEN 'FAILED' ELSE 'SUCCEEDED' END, 'idem-'||n, now() + interval '1 day', false, 'ref-'||n, c.created_at
  FROM (SELECT *, row_number() over () n FROM commitments LIMIT 200000) c;
INSERT INTO payment_transactions (id, intent_id, provider_code, provider_transaction_id, amount, currency, status, simulated, created_at)
  SELECT gen_random_uuid(), i.id, 'MTN_MOMO', 'tx-'||row_number() over (), 5000, 'RWF', 'SUCCEEDED', false, i.created_at FROM payment_intents i WHERE i.status = 'SUCCEEDED';
INSERT INTO ledger_journals (id, reference, kind, currency, source_event, idempotency_key, simulated, payment_transaction_id, group_id, posted_at)
  SELECT gen_random_uuid(), 'JR-'||row_number() over (), 'PAYMENT_RECEIPT', 'RWF', 'PAYMENT_WEBHOOK', 'receipt:'||t.id, false, t.id, i.group_id, t.created_at
  FROM payment_transactions t JOIN payment_intents i ON i.id = t.intent_id;
INSERT INTO ledger_entries (id, journal_id, line, account_code, direction, amount, currency)
  SELECT gen_random_uuid(), j.id, 1, 'PROVIDER_CLEARING', 'D', 5000, 'RWF' FROM ledger_journals j
  UNION ALL SELECT gen_random_uuid(), j.id, 2, 'CUSTOMER_FUNDS', 'C', 5000, 'RWF' FROM ledger_journals j;
RESET session_replication_role;
VACUUM ANALYZE;
SELECT count(*) FROM payment_transactions UNION ALL SELECT count(*) FROM ledger_journals UNION ALL SELECT count(*) FROM ledger_entries;
