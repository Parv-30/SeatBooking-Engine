package com.ledger.ledgerservice.provider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs with the outbox off, as {@link ProviderITBase} sets it. */
class ReportApiIT extends ProviderITBase {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String OTHER_KEY = "sk_test_other1_" + "b2".repeat(32);

    @Test
    void pagesReturnEveryPostingOnceInOrder() {
        UUID first = succeededPayment("report-1");
        UUID second = succeededPayment("report-2");
        UUID refund = newRefund(first, "refund:report-1", 1000);
        UUID third = succeededPayment("report-3");
        UUID otherRefund = newRefund(second, "refund:report-2", 2000);
        age();

        List<JsonNode> items = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        String after = null;
        do {
            JsonNode page = page("?limit=2" + (after == null ? "" : "&after=" + after));
            page.get("items").forEach(items::add);
            sizes.add(page.get("items").size());
            after = page.has("next") ? page.get("next").asString() : null;
        } while (after != null);

        assertThat(sizes).containsExactly(2, 2, 1);
        assertThat(items).extracting(i -> i.get("objectId").asString()).containsExactly(first.toString(),
                second.toString(), refund.toString(), third.toString(), otherRefund.toString());
        JsonNode charge = items.get(0);
        assertThat(charge.get("type").asString()).isEqualTo("CHARGE");
        assertThat(charge.get("reference").asString()).isEqualTo("report-1");
        assertThat(charge.get("paymentId").asString()).isEqualTo(first.toString());
        assertThat(charge.get("amountMinor").asLong()).isEqualTo(45000);
        assertThat(charge.get("currency").asString()).isEqualTo("INR");
        assertThat(charge.get("ledgerTransactionId").asString()).isEqualTo(column(first, "ledger_transaction_id"));
        JsonNode refunded = items.get(2);
        assertThat(refunded.get("type").asString()).isEqualTo("REFUND");
        assertThat(refunded.get("reference").asString()).isEqualTo("refund:report-1");
        assertThat(refunded.get("paymentId").asString()).isEqualTo(first.toString());
        assertThat(refunded.get("amountMinor").asLong()).isEqualTo(1000);
        assertThat(refunded.get("ledgerTransactionId").asString())
                .isEqualTo(refundColumn(refund, "ledger_transaction_id"));
    }

    @Test
    void postingsOfOneInstantArePagedByIdWithoutLoss() {
        succeededPayment("tie-1");
        succeededPayment("tie-2");
        succeededPayment("tie-3");
        jdbc.update("UPDATE transactions SET created_at = now() - interval '1 minute' "
                + "WHERE reference LIKE 'tie-%'");

        List<String> references = new ArrayList<>();
        String after = null;
        do {
            JsonNode page = page("?limit=1" + (after == null ? "" : "&after=" + after));
            page.get("items").forEach(i -> references.add(i.get("reference").asString()));
            after = page.has("next") ? page.get("next").asString() : null;
        } while (after != null);

        assertThat(references).containsExactlyInAnyOrder("tie-1", "tie-2", "tie-3");
    }

    @Test
    void theCursorNamesTheLastRowAndTheLastPageHasNone() {
        succeededPayment("cursor-1");
        succeededPayment("cursor-2");
        age();

        JsonNode page = page("?limit=1");
        JsonNode item = page.get("items").get(0);
        assertThat(new String(Base64.getUrlDecoder().decode(page.get("next").asString()), StandardCharsets.UTF_8))
                .isEqualTo(item.get("createdAt").asString() + "|" + item.get("ledgerTransactionId").asString());
        assertThat(page("?limit=2").has("next")).isFalse();
        assertThat(page("").get("items")).hasSize(2);
    }

    @Test
    void aPostingYoungerThanFiveSecondsIsWithheld() {
        succeededPayment("old");
        age();
        succeededPayment("young");

        JsonNode page = page("?limit=1");

        assertThat(page.get("items")).extracting(i -> i.get("reference").asString()).containsExactly("old");
        assertThat(page.has("next")).isFalse();
    }

    @Test
    void aMerchantSeesOnlyItsOwnPostingsEvenUnderTheSameReference() {
        UUID mine = succeededPayment("shared");
        UUID myRefund = newRefund(mine, "refund:shared", 1000);
        UUID theirs = otherMerchantsPayment("shared");
        UUID theirRefund = UUID.fromString(field(send("POST", "/v1/payments/" + theirs + "/refunds",
                Map.of("Authorization", "Bearer " + OTHER_KEY, "Idempotency-Key", "refund:shared"),
                refundBody("refund:shared", 500)), "refundId"));
        assertThat(refundColumn(theirRefund, "status")).isEqualTo("SUCCEEDED");
        age();

        assertThat(page("").get("items")).extracting(i -> i.get("objectId").asString())
                .containsExactly(mine.toString(), myRefund.toString());
        assertThat(page(OTHER_KEY, "").get("items")).extracting(i -> i.get("objectId").asString())
                .containsExactly(theirs.toString(), theirRefund.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/v1/reports/transactions?limit=0", "/v1/reports/transactions?limit=501",
            "/v1/reports/transactions?limit=x", "/v1/reports/transactions?limit=",
            "/v1/reports/transactions?after=", "/v1/reports/transactions?after=***",
            "/v1/reports/transactions?after=bm8tYmFy",
            // "yesterday|7e000000-0000-4000-8000-000000000001"
            "/v1/reports/transactions?after=eWVzdGVyZGF5fDdlMDAwMDAwLTAwMDAtNDAwMC04MDAwLTAwMDAwMDAwMDAwMQ",
            // "+1000000000-01-01T00:00:00Z|7e000000-0000-4000-8000-000000000001"
            "/v1/reports/transactions?after="
                    + "KzEwMDAwMDAwMDAtMDEtMDFUMDA6MDA6MDBafDdlMDAwMDAwLTAwMDAtNDAwMC04MDAwLTAwMDAwMDAwMDAwMQ",
            "/v1/reports/integrity?fresh=yes"})
    void aMalformedParameterIsRefused(String path) {
        HttpResponse<String> response = get(path);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        assertThat(field(response, "code")).isEqualTo("INVALID_REQUEST");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/reports/transactions", "/v1/reports/integrity"})
    void aReportNeedsAKey(String path) {
        HttpResponse<String> response = send("GET", path, Map.of(), null);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(field(response, "code")).isEqualTo("BAD_KEY");
    }

    @Test
    void aHealthyLedgerReportsZeros() {
        succeededPayment("healthy");

        JsonNode report = integrity("?fresh=true");

        assertThat(report.get("status").asString()).isEqualTo("COMPLETED");
        assertThat(report.get("finishedAt").asString()).isNotEmpty();
        for (String count : List.of("entriesImbalanceCount", "accountBalanceMismatchCount",
                "currencyMismatchCount", "deadWebhookCount", "overdueObjectCount")) {
            assertThat(report.get(count).asInt()).as(count).isZero();
        }
    }

    @Test
    void aBalanceChangedBySqlIsCountedAndTheStoredRunIsServedWithoutFresh() {
        jdbc.update("UPDATE accounts SET balance_minor = balance_minor + 1 WHERE account_ref = ?", REVENUE);
        JsonNode fresh;
        try {
            fresh = integrity("?fresh=true");
        } finally {
            jdbc.update("UPDATE accounts SET balance_minor = balance_minor - 1 WHERE account_ref = ?", REVENUE);
        }
        assertThat(fresh.get("accountBalanceMismatchCount").asInt()).isEqualTo(1);
        assertThat(fresh.get("entriesImbalanceCount").asInt()).isZero();

        // A run still going says nothing yet, so it is not the last one.
        UUID running = UUID.randomUUID();
        jdbc.update("INSERT INTO reconciliation_runs (id, started_at, status) VALUES (?, now(), 'RUNNING')",
                running);
        try {
            for (String query : List.of("", "?fresh=false")) {
                JsonNode stored = integrity(query);
                assertThat(stored.get("runId")).isEqualTo(fresh.get("runId"));
                assertThat(stored.get("accountBalanceMismatchCount").asInt()).isEqualTo(1);
            }
        } finally {
            jdbc.update("DELETE FROM reconciliation_runs WHERE id = ?", running);
        }
        assertThat(integrity("?fresh=true").get("accountBalanceMismatchCount").asInt()).isZero();
    }

    @Test
    void aFailedRunHasNoCountsOfChecksItDidNotMake() {
        UUID failed = UUID.randomUUID();
        jdbc.update("INSERT INTO reconciliation_runs (id, started_at, finished_at, status) "
                + "VALUES (?, now() + interval '1 hour', now(), 'FAILED')", failed);
        try {
            JsonNode report = integrity("");

            assertThat(report.get("status").asString()).isEqualTo("FAILED");
            assertThat(report.propertyNames()).containsExactlyInAnyOrder(
                    "runId", "finishedAt", "status", "deadWebhookCount", "overdueObjectCount");
        } finally {
            jdbc.update("DELETE FROM reconciliation_runs WHERE id = ?", failed);
        }
    }

    @Test
    void withNoFinishedRunThereIsNothingToReport() {
        jdbc.update("DELETE FROM reconciliation_findings");
        jdbc.update("DELETE FROM reconciliation_runs");

        HttpResponse<String> response = get("/v1/reports/integrity");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(404);
        assertThat(field(response, "code")).isEqualTo("NOT_FOUND");
    }

    @Test
    void deadWebhooksAndOverdueObjectsAreTheMerchantsOwn() {
        // Terminal and old: neither counts.
        UUID done = succeededPayment("done");
        newRefund(done, "refund:done", 1000);
        UUID declined = newPayment("declined");
        jdbc.update("UPDATE provider_payment SET status = 'FAILED', auth_void_status = 'DONE' "
                + "WHERE payment_id = ?", declined);
        // Unfinished and old: each counts.
        for (String status : List.of("PROCESSING", "CAPTURED", "VOID_PENDING", "VOID_ESCALATED")) {
            setStatus(newPayment("stuck-" + status), status);
        }
        UUID authorizationHeld = newPayment("held");
        jdbc.update("UPDATE provider_payment SET status = 'FAILED', auth_void_status = 'ESCALATED' "
                + "WHERE payment_id = ?", authorizationHeld);
        UUID stuckRefund = newRefund(done, "refund:stuck", 1000);
        jdbc.update("UPDATE provider_refund SET status = 'ESCALATED' WHERE refund_id = ?", stuckRefund);
        jdbc.update("UPDATE provider_payment SET created_at = now() - interval '31 minutes'");
        jdbc.update("UPDATE provider_refund SET created_at = now() - interval '31 minutes'");
        // Unfinished but not yet overdue.
        newPayment("recent");
        jdbc.update("UPDATE webhook_event SET status = 'DEAD' WHERE body LIKE ?", "%\"reference\":\"done\"%");
        UUID theirs = otherMerchantsPayment("theirs");
        jdbc.update("UPDATE provider_payment SET status = 'CAPTURED', created_at = now() - interval '1 hour' "
                + "WHERE payment_id = ?", theirs);
        jdbc.update("UPDATE webhook_event SET status = 'DEAD' WHERE merchant_id = 'other'");

        JsonNode report = integrity("?fresh=true");

        assertThat(report.get("overdueObjectCount").asInt()).isEqualTo(6);
        assertThat(report.get("deadWebhookCount").asInt()).isEqualTo(1);
    }

    /** Past the five seconds in which a posting is withheld; the order stays. */
    private void age() {
        jdbc.update("UPDATE transactions SET created_at = created_at - interval '1 minute'");
    }

    /** A succeeded payment of a second merchant, who has a key of their own. */
    private UUID otherMerchantsPayment(String reference) {
        jdbc.update("INSERT INTO merchant (merchant_id, webhook_url) VALUES ('other', 'http://127.0.0.1:1/other') "
                + "ON CONFLICT DO NOTHING");
        jdbc.update("INSERT INTO merchant_api_key (key_id, merchant_id, secret_sha256, status) "
                + "VALUES ('other1', 'other', ?, 'ACTIVE') ON CONFLICT DO NOTHING", sha256(OTHER_KEY));
        gatewayWorks();
        UUID id = payments.insertOrReplay("other", "key-" + reference, request(reference, 45000))
                .payment().paymentId();
        while (driver.advance(id)) {
            // authorize, capture, post
        }
        assertThat(status(id)).isEqualTo("SUCCEEDED");
        return id;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode page(String query) {
        return page(API_KEY, query);
    }

    private JsonNode page(String key, String query) {
        return json(send("GET", "/v1/reports/transactions" + query, Map.of("Authorization", "Bearer " + key), null));
    }

    private JsonNode integrity(String query) {
        return json(get("/v1/reports/integrity" + query));
    }

    private static JsonNode json(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }
}
