-- Account ownership: the Keycloak preferred_username of the end user who owns the account.
-- NULL means "owned by nobody" (platform clearing accounts, legacy rows): only ADMIN or trusted
-- internal callers can see or debit those. Enforcement lives in ledger-service's controllers
-- (see com.ledger.ledgerservice.security.AccountAccessGuard).
ALTER TABLE accounts ADD COLUMN owner_username VARCHAR(128) NULL;
CREATE INDEX idx_accounts_owner_username ON accounts(owner_username);

-- Demo wallets for the web UI's Keycloak demo users. alice's two accounts share one wallet
-- group (account_group_id, added in V3); bob has his own. Balances start at 0.
INSERT INTO accounts (id, account_ref, display_name, currency, balance_minor, status, account_group_id, owner_username)
VALUES
    (gen_random_uuid(), 'alice-usd', 'Alice (USD)', 'USD', 0, 'ACTIVE', 'a11ce000-0000-4000-8000-000000000001', 'alice'),
    (gen_random_uuid(), 'alice-eur', 'Alice (EUR)', 'EUR', 0, 'ACTIVE', 'a11ce000-0000-4000-8000-000000000001', 'alice'),
    (gen_random_uuid(), 'bob-usd',   'Bob (USD)',   'USD', 0, 'ACTIVE', 'b0b00000-0000-4000-8000-000000000001', 'bob')
ON CONFLICT (account_ref) DO NOTHING;
