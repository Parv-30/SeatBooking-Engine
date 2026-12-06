-- 1. Seed the remaining external clearing accounts.
-- V7 only seeded external-clearing-USD, but Gateway Simulator posts deposits/withdrawals in the
-- account's own currency (external-clearing-<CCY>), so EUR and GBP must exist as well. Same
-- rules as V7: platform-owned suspense accounts that POST /accounts refuses to create
-- (ReservedAccountRefException), seeded here with a zero balance and no account group.
INSERT INTO accounts (id, account_ref, display_name, currency, balance_minor, status, account_group_id)
VALUES
    (gen_random_uuid(), 'external-clearing-EUR', 'External Clearing (EUR)', 'EUR', 0, 'ACTIVE', NULL),
    (gen_random_uuid(), 'external-clearing-GBP', 'External Clearing (GBP)', 'GBP', 0, 'ACTIVE', NULL)
ON CONFLICT (account_ref) DO NOTHING;

-- 2. Currency-aware zero-sum trigger (bug C2).
-- V2's version summed amount_minor across ALL entries of a transaction regardless of currency,
-- so a 100 USD debit balanced by a 100 GBP credit passed. Entries must now (a) net to zero per
-- (transaction_id, currency) and (b) carry their account's currency. The trigger itself
-- (trg_entries_zero_sum, deferred to commit) is unchanged; only its function is replaced.
CREATE OR REPLACE FUNCTION check_entries_zero_sum() RETURNS TRIGGER AS $$
DECLARE
    bad_currency CHAR(3);
    net BIGINT;
    account_currency CHAR(3);
BEGIN
    SELECT a.currency INTO account_currency FROM accounts a WHERE a.id = NEW.account_id;
    IF account_currency IS DISTINCT FROM NEW.currency THEN
        RAISE EXCEPTION 'entry currency % does not match account % currency %',
            NEW.currency, NEW.account_id, account_currency;
    END IF;

    SELECT e.currency,
           SUM(CASE WHEN e.direction = 'DEBIT' THEN e.amount_minor ELSE -e.amount_minor END)
    INTO bad_currency, net
    FROM entries e
    WHERE e.transaction_id = NEW.transaction_id
    GROUP BY e.currency
    HAVING SUM(CASE WHEN e.direction = 'DEBIT' THEN e.amount_minor ELSE -e.amount_minor END) <> 0
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION 'entries for transaction % do not sum to zero in currency % (net = %)',
            NEW.transaction_id, bad_currency, net;
    END IF;

    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

-- 3. New reconciliation finding types (bug M6): account balance vs sum of its entries, and
-- entry currency vs account currency. The V1 inline CHECK got Postgres's default name.
ALTER TABLE reconciliation_findings DROP CONSTRAINT reconciliation_findings_finding_type_check;
ALTER TABLE reconciliation_findings ADD CONSTRAINT reconciliation_findings_finding_type_check
    CHECK (finding_type IN ('ENTRIES_NOT_ZERO', 'OUTBOX_MISSING', 'OUTBOX_STUCK_UNPUBLISHED',
                            'ACCOUNT_BALANCE_MISMATCH', 'ENTRY_CURRENCY_MISMATCH'));

-- 4. Outbox rows the Transaction Processor has confirmed PUBLISHED/CONSUMED (bug H2).
-- The stuck-outbox check used to re-read the oldest 500 stale outbox rows on every run, so once
-- 500 healthy rows were older than any new stuck row, the new row was never examined. Rows
-- confirmed healthy are recorded here and excluded from later runs, so each run only looks at
-- rows that have never been confirmed. Deliberately a separate table (not a column on outbox):
-- outbox is captured by the Processor's CDC, so updating its rows would emit change events.
-- No FK to outbox, so deleting outbox rows (tests, retention) never fails on this table.
CREATE TABLE reconciliation_outbox_confirmations (
    outbox_id     UUID PRIMARY KEY,
    confirmed_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
