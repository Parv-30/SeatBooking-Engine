package com.ledger.ledgerservice.provider;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ledger.ledgerservice.merchant.MerchantContext;
import com.ledger.ledgerservice.merchant.ProviderError;
import com.ledger.ledgerservice.reconciliation.ReconciliationService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * The reports of the merchant API (RFC 0002 section 9.2): what a merchant checks its own records
 * against, in place of database access.
 */
@RestController
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class ReportController {

    private static final int DEFAULT_LIMIT = 200;
    private static final int MAX_LIMIT = 500;
    private static final Instant MAX_CURSOR_TIME = Instant.parse("9999-12-31T23:59:59Z");
    private static final Cursor START = new Cursor(Instant.EPOCH, new UUID(0, 0));

    /*
     * A posting is this merchant's if an object of theirs names it. The reference alone would not do:
     * it is unique only per merchant. Amount and currency are the ledger's own. A posting younger than
     * 5 seconds is withheld: its time is taken before the commit, so one that commits late could
     * otherwise appear behind a cursor already handed out.
     */
    private static final String POSTINGS = """
            WITH mine AS (
                SELECT ledger_transaction_id AS transaction_id, payment_id AS object_id, payment_id
                  FROM provider_payment WHERE merchant_id = ?
                 UNION ALL
                SELECT ledger_transaction_id, refund_id, payment_id FROM provider_refund WHERE merchant_id = ?)
            SELECT t.id, t.transaction_type, t.reference, e.amount_minor, e.currency, t.created_at,
                   m.object_id, m.payment_id
              FROM mine m
              JOIN transactions t ON t.id = m.transaction_id
              JOIN entries e ON e.transaction_id = t.id AND e.direction = 'DEBIT'
             WHERE t.created_at <= now() - interval '5 seconds' AND (t.created_at, t.id) > (?, ?)
             ORDER BY t.created_at, t.id
             LIMIT ?
            """;

    private static final String DEAD_WEBHOOKS =
            "SELECT COUNT(*) FROM webhook_event WHERE merchant_id = ? AND status = 'DEAD'";

    /* Unfinished work: a failed payment still counts while its card authorization is to be released. */
    private static final String OVERDUE_OBJECTS = """
            SELECT (SELECT COUNT(*) FROM provider_payment
                     WHERE merchant_id = ? AND created_at < now() - interval '30 minutes'
                       AND (status IN ('PROCESSING', 'CAPTURED', 'VOID_PENDING', 'VOID_ESCALATED')
                            OR (status = 'FAILED' AND auth_void_status IN ('PENDING', 'ESCALATED'))))
                 + (SELECT COUNT(*) FROM provider_refund
                     WHERE merchant_id = ? AND created_at < now() - interval '30 minutes'
                       AND status IN ('PROCESSING', 'ESCALATED'))
            """;

    /** One posting. {@code objectId} is the payment or refund it belongs to. */
    public record Item(UUID ledgerTransactionId, String type, String reference, long amountMinor, String currency,
                       String createdAt, UUID objectId, UUID paymentId) {
    }

    /** {@code next} is left out on the last page. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Page(List<Item> items, String next) {
    }

    /**
     * The ledger's own checks cover the whole ledger; the webhook and object counts are the
     * merchant's. The check counts are left out unless the run completed: unknown is not zero.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Integrity(UUID runId, String finishedAt, String status, Integer entriesImbalanceCount,
                            Integer accountBalanceMismatchCount, Integer currencyMismatchCount,
                            long deadWebhookCount, long overdueObjectCount) {
    }

    private record Cursor(Instant createdAt, UUID id) {

        String encode() {
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString((createdAt + "|" + id).getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String text) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(text), StandardCharsets.UTF_8)
                        .split("\\|", -1);
                if (parts.length != 2) {
                    throw CreatePaymentRequest.invalid();
                }
                Instant createdAt = Instant.parse(parts[0]);
                // Beyond this the database cannot compare.
                if (createdAt.isBefore(Instant.EPOCH) || createdAt.isAfter(MAX_CURSOR_TIME)) {
                    throw CreatePaymentRequest.invalid();
                }
                return new Cursor(createdAt, UUID.fromString(parts[1]));
            } catch (IllegalArgumentException | DateTimeException e) {
                throw CreatePaymentRequest.invalid();
            }
        }
    }

    /*
     * A run scans every transaction, entry and account on a pooled connection, so an API caller may not
     * start several. One run per instance; the permit is taken before any database work, so a refused
     * caller waits on nothing and holds no connection.
     */
    private final Semaphore freshRun = new Semaphore(1);
    private final JdbcTemplate jdbc;
    private final ReconciliationService reconciliation;

    public ReportController(JdbcTemplate jdbc, ReconciliationService reconciliation) {
        this.jdbc = jdbc;
        this.reconciliation = reconciliation;
    }

    @GetMapping("/v1/reports/transactions")
    public Page transactions(@RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
                             @RequestParam(name = "after", required = false) String after,
                             @RequestParam(name = "limit", required = false) String limit) {
        Cursor from = after == null ? START : Cursor.decode(after);
        int size = limit(limit);
        // One more than asked for says whether another page follows.
        List<Item> items = jdbc.query(POSTINGS, (rs, row) -> new Item(
                        rs.getObject("id", UUID.class), rs.getString("transaction_type"), rs.getString("reference"),
                        rs.getLong("amount_minor"), rs.getString("currency"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant().toString(),
                        rs.getObject("object_id", UUID.class), rs.getObject("payment_id", UUID.class)),
                merchant.merchantId(), merchant.merchantId(), from.createdAt().atOffset(ZoneOffset.UTC), from.id(),
                size + 1);
        if (items.size() <= size) {
            return new Page(items, null);
        }
        Item last = items.get(size - 1);
        return new Page(items.subList(0, size),
                new Cursor(Instant.parse(last.createdAt()), last.ledgerTransactionId()).encode());
    }

    @GetMapping("/v1/reports/integrity")
    public Integrity integrity(@RequestAttribute(MerchantContext.REQUEST_ATTRIBUTE) MerchantContext merchant,
                               @RequestParam(name = "fresh", required = false) String fresh) {
        if (fresh != null && !fresh.equals("true") && !fresh.equals("false")) {
            throw CreatePaymentRequest.invalid();
        }
        // A run still going has no result yet, so it is not the last one.
        UUID runId = "true".equals(fresh)
                ? freshRunId()
                : jdbc.queryForList("SELECT id FROM reconciliation_runs WHERE status <> 'RUNNING' "
                                + "ORDER BY started_at DESC LIMIT 1", UUID.class)
                        .stream().findFirst().orElseThrow(PaymentController::notFound);
        long deadWebhooks = jdbc.queryForObject(DEAD_WEBHOOKS, Long.class, merchant.merchantId());
        long overdue = jdbc.queryForObject(OVERDUE_OBJECTS, Long.class, merchant.merchantId(), merchant.merchantId());
        return jdbc.queryForObject("""
                SELECT r.finished_at, r.status, r.entries_imbalance_count,
                       COUNT(f.id) FILTER (WHERE f.finding_type = 'ACCOUNT_BALANCE_MISMATCH') AS balance,
                       COUNT(f.id) FILTER (WHERE f.finding_type = 'ENTRY_CURRENCY_MISMATCH') AS currency
                  FROM reconciliation_runs r LEFT JOIN reconciliation_findings f ON f.run_id = r.id
                 WHERE r.id = ? GROUP BY r.id
                """, (rs, row) -> {
            boolean completed = "COMPLETED".equals(rs.getString("status"));
            OffsetDateTime finished = rs.getObject("finished_at", OffsetDateTime.class);
            return new Integrity(runId, finished == null ? null : finished.toInstant().toString(),
                    rs.getString("status"),
                    completed ? rs.getInt("entries_imbalance_count") : null,
                    completed ? rs.getInt("balance") : null,
                    completed ? rs.getInt("currency") : null,
                    deadWebhooks, overdue);
        }, runId);
    }

    /**
     * Another caller's run is not served as this one's result (it may have started before this request, and
     * may fail), and waiting would hold a request thread: the caller is refused with 429 and retries.
     */
    private UUID freshRunId() {
        if (!freshRun.tryAcquire()) {
            throw new ProviderError(429, "RECONCILIATION_RUNNING");
        }
        try {
            return reconciliation.runReconciliation().getId();
        } finally {
            freshRun.release();
        }
    }

    private static int limit(String limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        try {
            int size = Integer.parseInt(limit);
            if (size >= 1 && size <= MAX_LIMIT) {
                return size;
            }
        } catch (NumberFormatException e) {
            // refused below
        }
        throw CreatePaymentRequest.invalid();
    }
}
