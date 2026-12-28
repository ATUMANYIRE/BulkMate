-- Every row returned by a check is a violation. The run script prints the count per check; all must be 0.
-- (Scoped to the load-test accounts so the dev seed data cannot mask or cause a failure.)
\set ON_ERROR_STOP off
SELECT 'group_counters_match_commitments' AS check, count(*) AS violations FROM buying_groups g
  WHERE g.status NOT IN ('CANCELLED', 'FAILED')
    AND (g.committed_quantity <> COALESCE((SELECT SUM(c.quantity) FROM commitments c WHERE c.group_id = g.id AND c.status IN ('ACTIVE','LOCKED','PAYMENT_PENDING','PAID','FULFILLED')), 0)
      OR g.participant_count <> (SELECT count(*) FROM commitments c WHERE c.group_id = g.id AND c.status IN ('ACTIVE','LOCKED','PAYMENT_PENDING','PAID','FULFILLED')))
UNION ALL SELECT 'group_never_over_its_maximum', count(*) FROM buying_groups g WHERE g.max_quantity IS NOT NULL AND g.committed_quantity > g.max_quantity
UNION ALL SELECT 'user_never_over_per_user_limit', count(*) FROM commitments c JOIN buying_groups g ON g.id = c.group_id
  WHERE g.max_quantity_per_user IS NOT NULL AND c.quantity > g.max_quantity_per_user AND c.status IN ('ACTIVE','LOCKED','PAYMENT_PENDING','PAID')
UNION ALL SELECT 'one_live_commitment_per_user_per_group', count(*) FROM (SELECT group_id, user_id FROM commitments WHERE status IN ('ACTIVE','LOCKED','PAYMENT_PENDING','PAID') GROUP BY 1, 2 HAVING count(*) > 1) x
UNION ALL SELECT 'at_most_one_payment_intent_per_commitment', count(*) FROM (SELECT commitment_id FROM payment_intents GROUP BY 1 HAVING count(*) > 1) x
UNION ALL SELECT 'at_most_one_paying_capture_per_intent', count(*) FROM (SELECT intent_id FROM payment_transactions WHERE status = 'SUCCEEDED' GROUP BY 1 HAVING count(*) > 1) x
UNION ALL SELECT 'paid_commitment_has_a_paid_intent', count(*) FROM commitments c WHERE c.status = 'PAID' AND NOT EXISTS (SELECT 1 FROM payment_intents i WHERE i.commitment_id = c.id AND i.status IN ('SUCCEEDED','PARTIALLY_REFUNDED','REFUND_PENDING','REFUNDED'))
UNION ALL SELECT 'paid_intent_has_exactly_one_capture', count(*) FROM payment_intents i WHERE i.status IN ('SUCCEEDED','PARTIALLY_REFUNDED','REFUND_PENDING','REFUNDED') AND (SELECT count(*) FROM payment_transactions t WHERE t.intent_id = i.id AND t.status = 'SUCCEEDED') <> 1
UNION ALL SELECT 'refunds_never_exceed_capture', count(*) FROM (SELECT t.id FROM payment_transactions t JOIN refunds r ON r.transaction_id = t.id AND r.status <> 'FAILED' GROUP BY t.id, t.amount HAVING SUM(r.amount) > t.amount) x
UNION ALL SELECT 'ledger_journals_balanced', count(*) FROM (SELECT journal_id FROM ledger_entries GROUP BY 1 HAVING SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END) <> 0) x
UNION ALL SELECT 'ledger_clearing_equals_captured_minus_refunded', count(*) FROM (
    SELECT currency, SUM(CASE WHEN direction = 'D' THEN amount ELSE -amount END) AS net FROM ledger_entries WHERE account_code = 'PROVIDER_CLEARING' GROUP BY currency) l
  FULL JOIN (SELECT c.currency, c.cap - COALESCE(r.ref, 0) AS net FROM (SELECT currency, SUM(amount) AS cap FROM payment_transactions WHERE status IN ('SUCCEEDED','REJECTED') GROUP BY currency) c
             LEFT JOIN (SELECT currency, SUM(amount) AS ref FROM refunds WHERE status = 'SUCCEEDED' GROUP BY currency) r ON r.currency = c.currency) s ON s.currency = l.currency
  WHERE COALESCE(l.net, 0) <> COALESCE(s.net, 0)
UNION ALL SELECT 'every_capture_has_a_receipt_journal', count(*) FROM payment_transactions t WHERE t.status IN ('SUCCEEDED','REJECTED') AND NOT EXISTS (SELECT 1 FROM ledger_journals j WHERE j.payment_transaction_id = t.id AND j.kind = 'PAYMENT_RECEIPT')
UNION ALL SELECT 'outbox_dead_letters', count(*) FROM outbox_events WHERE status = 'DEAD_LETTER'
UNION ALL SELECT 'outbox_not_finished', count(*) FROM outbox_events WHERE status IN ('PENDING','RETRY','PROCESSING');
