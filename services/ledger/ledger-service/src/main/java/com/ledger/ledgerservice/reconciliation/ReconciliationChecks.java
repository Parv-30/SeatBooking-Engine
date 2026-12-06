package com.ledger.ledgerservice.reconciliation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Holds the {@code @Transactional} boundary for the read-only, DB-only portion of a
 * reconciliation run (zero-sum, missing-outbox, balance and currency checks, plus gathering
 * candidate rows for the stuck-outbox check). Split out of {@link ReconciliationService} into
 * its own Spring-managed bean for two reasons, mirroring the split already used by
 * {@code TransactionService}/{@code TransactionPoster}:
 *
 * <ol>
 *   <li>A same-class (self-invocation) call to an {@code @Transactional} method silently
 *       bypasses Spring's transactional proxy and runs with no transaction at all.</li>
 *   <li>More importantly here: {@link ReconciliationService#runReconciliation()} also makes a
 *       blocking HTTP call to the Transaction Processor (the stuck-outbox cross-service lookup) and
 *       writes the run's final COMPLETED/FAILED status. Those must NOT share a transaction
 *       with these DB checks -- an HTTP call inside a Spring transaction would hold a DB
 *       connection open for the full duration of the call (including any timeout), and if the
 *       HTTP call throws, {@code @Transactional}'s default rollback rule would roll back
 *       everything read/written by this method too, which is irrelevant to whether the HTTP
 *       call itself succeeded. Keeping the DB checks in their own short, read-only transaction
 *       that commits (or simply ends, since it is read-only) before the HTTP call starts avoids
 *       both problems.</li>
 * </ol>
 */
@Component
class ReconciliationChecks {

    /**
     * A committed transaction is only expected to have its outbox row present after this
     * grace window, so an in-flight request whose transaction insert and outbox insert land in
     * the same DB transaction (they do, per TransactionPoster) is never flagged just for
     * being freshly created milliseconds ago.
     */
    private static final Duration OUTBOX_GRACE_WINDOW = Duration.ofMinutes(1);

    /** How old an outbox row must be before it is even considered for the stuck check. */
    private static final Duration STUCK_THRESHOLD = Duration.ofMinutes(2);

    /**
     * Caps how many stale outbox rows a single reconciliation run will pull back, to keep one
     * run's query, result set and Processor batch-status call bounded. Only rows NOT yet
     * confirmed PUBLISHED/CONSUMED by the Processor are candidates (see
     * {@code reconciliation_outbox_confirmations}, V9): confirmed rows are recorded by
     * {@link ReconciliationFindingsWriter#completeRun} and never re-examined. Previously this
     * cap applied to ALL stale rows ordered oldest-first, and outbox rows are never deleted, so
     * once 500 healthy rows existed every run re-checked the same 500 and a newer stuck row was
     * never seen (bug H2). Now the window only stays full if 500+ rows are genuinely stuck, in
     * which case the alert is already firing; a larger backlog is worked through across runs.
     */
    private static final int STALE_OUTBOX_ROW_LIMIT = 500;

    private final JdbcTemplate jdbcTemplate;

    /** The property TransactionPoster uses: with no outbox rows written there is nothing to check. */
    private final boolean outboxEnabled;

    ReconciliationChecks(JdbcTemplate jdbcTemplate,
                         @Value("${ledger.outbox.enabled:true}") boolean outboxEnabled) {
        this.jdbcTemplate = jdbcTemplate;
        this.outboxEnabled = outboxEnabled;
    }

    record StaleOutboxRow(UUID outboxId, UUID aggregateId) {
    }

    /** An account whose stored balance differs from the net of its entries (credits minus debits). */
    record BalanceMismatch(UUID accountId, String accountRef, long balanceMinor, long entriesNetMinor) {
    }

    /** An entry written in a different currency from the account it is posted to. */
    record CurrencyMismatch(UUID entryId, UUID transactionId, String accountRef, String entryCurrency,
                             String accountCurrency) {
    }

    record CheckResults(int transactionsChecked, List<UUID> imbalancedTransactionIds,
                         List<UUID> missingOutboxTransactionIds, List<StaleOutboxRow> staleOutboxRows,
                         List<BalanceMismatch> balanceMismatches, List<CurrencyMismatch> currencyMismatches) {
    }

    @Transactional(readOnly = true)
    CheckResults runDbChecks() {
        int checked = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM transactions", Integer.class);
        List<UUID> imbalanced = checkEntriesZeroSum();
        List<UUID> missingOutbox = outboxEnabled ? checkOutboxMissing() : List.of();
        // Empty stale rows also mean the Transaction Processor is never called.
        List<StaleOutboxRow> stale = outboxEnabled ? findStaleOutboxRows() : List.of();
        List<BalanceMismatch> balanceMismatches = checkAccountBalancesMatchEntries();
        List<CurrencyMismatch> currencyMismatches = checkEntryCurrencyMatchesAccount();
        return new CheckResults(checked, imbalanced, missingOutbox, stale, balanceMismatches, currencyMismatches);
    }

    /**
     * Zero-sum per (transaction, currency): summing amounts across currencies let a 100 USD
     * debit "balance" a 100 GBP credit (bug C2). A transaction is reported once even if several
     * of its currencies are off.
     */
    private List<UUID> checkEntriesZeroSum() {
        return jdbcTemplate.queryForList("""
                SELECT DISTINCT transaction_id FROM (
                    SELECT transaction_id FROM entries
                    GROUP BY transaction_id, currency
                    HAVING SUM(CASE WHEN direction='DEBIT' THEN amount_minor ELSE -amount_minor END) <> 0
                ) imbalanced
                """, UUID.class);
    }

    /**
     * Every account's balance_minor must equal its credits minus its debits (bug M6). Accounts
     * with no entries must therefore have a zero balance -- an account seeded with a balance
     * directly in SQL is reported, since that money is not backed by any entry. One statement,
     * so balances and entries are read from the same snapshot.
     */
    private List<BalanceMismatch> checkAccountBalancesMatchEntries() {
        return jdbcTemplate.query("""
                SELECT a.id, a.account_ref, a.balance_minor,
                       COALESCE(SUM(CASE WHEN e.direction = 'CREDIT' THEN e.amount_minor
                                         ELSE -e.amount_minor END), 0) AS entries_net
                FROM accounts a
                LEFT JOIN entries e ON e.account_id = a.id
                GROUP BY a.id, a.account_ref, a.balance_minor
                HAVING a.balance_minor <> COALESCE(SUM(CASE WHEN e.direction = 'CREDIT' THEN e.amount_minor
                                                            ELSE -e.amount_minor END), 0)
                ORDER BY a.account_ref
                """, (rs, i) -> new BalanceMismatch(rs.getObject("id", UUID.class), rs.getString("account_ref"),
                rs.getLong("balance_minor"), rs.getLong("entries_net")));
    }

    /** Every entry must be in its account's currency (bug M6; also enforced by the V9 trigger). */
    private List<CurrencyMismatch> checkEntryCurrencyMatchesAccount() {
        return jdbcTemplate.query("""
                SELECT e.id, e.transaction_id, a.account_ref, e.currency AS entry_currency,
                       a.currency AS account_currency
                FROM entries e
                JOIN accounts a ON a.id = e.account_id
                WHERE e.currency <> a.currency
                ORDER BY e.transaction_id
                """, (rs, i) -> new CurrencyMismatch(rs.getObject("id", UUID.class),
                rs.getObject("transaction_id", UUID.class), rs.getString("account_ref"),
                rs.getString("entry_currency"), rs.getString("account_currency")));
    }

    /**
     * REVERSED transactions are included: a transaction is REVERSED only after it was POSTED
     * (and its outbox row written in the same DB transaction), so a missing row is just as
     * much a gap for them -- filtering on POSTED alone hid every reversed original.
     */
    private List<UUID> checkOutboxMissing() {
        return jdbcTemplate.queryForList("""
                SELECT t.id FROM transactions t
                LEFT JOIN outbox o ON o.aggregate_id = t.id AND o.aggregate_type = 'TRANSACTION'
                WHERE t.status IN ('POSTED', 'REVERSED')
                  AND o.id IS NULL
                  AND t.created_at < now() - (? || ' seconds')::interval
                """, UUID.class, OUTBOX_GRACE_WINDOW.toSeconds());
    }

    private List<StaleOutboxRow> findStaleOutboxRows() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT o.id, o.aggregate_id FROM outbox o
                WHERE o.created_at < now() - (? || ' seconds')::interval
                  AND NOT EXISTS (SELECT 1 FROM reconciliation_outbox_confirmations c WHERE c.outbox_id = o.id)
                ORDER BY o.created_at
                LIMIT ?
                """, STUCK_THRESHOLD.toSeconds(), STALE_OUTBOX_ROW_LIMIT);
        return rows.stream()
                .map(row -> new StaleOutboxRow((UUID) row.get("id"), (UUID) row.get("aggregate_id")))
                .toList();
    }
}
