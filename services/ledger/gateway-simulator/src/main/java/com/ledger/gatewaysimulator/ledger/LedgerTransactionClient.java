package com.ledger.gatewaysimulator.ledger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;

@Component
public class LedgerTransactionClient {

    /** Ledger Service only accepts clearing-account postings from callers that send this (C1). */
    public static final String INTERNAL_CALLER_HEADER = "X-Internal-Caller";
    public static final String INTERNAL_CALLER_NAME = "gateway-simulator";

    /** Ledger responses that are a definitive "no": retrying the same request cannot succeed. */
    private static final Set<Integer> DEFINITIVE_REJECTION_STATUSES = Set.of(400, 403, 404, 409, 422);

    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(5);

    private final RestClient restClient;

    public LedgerTransactionClient(String ledgerBaseUrl) {
        this(ledgerBaseUrl, DEFAULT_CONNECT_TIMEOUT.toMillis(), DEFAULT_READ_TIMEOUT.toMillis());
    }

    @Autowired
    public LedgerTransactionClient(@Value("${ledger.base-url}") String ledgerBaseUrl,
                                    @Value("${ledger.connect-timeout-ms:2000}") long connectTimeoutMs,
                                    @Value("${ledger.read-timeout-ms:5000}") long readTimeoutMs) {
        // M21: without explicit timeouts a hung ledger blocks the caller (and any resources it
        // holds) indefinitely.
        // java.net.http-based on purpose: HttpURLConnection (SimpleClientHttpRequestFactory)
        // silently re-sends a POST after a read failure, defeating the read timeout.
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.restClient = RestClient.builder()
                .baseUrl(ledgerBaseUrl)
                .requestFactory(requestFactory)
                .defaultHeader(INTERNAL_CALLER_HEADER, INTERNAL_CALLER_NAME)
                .build();
    }

    record Request(String debitAccountRef, String creditAccountRef, long amountMinor,
                   String currency, String description, String transactionType) {
    }

    record Response(UUID transactionId, String status) {
    }

    /**
     * Posts a transaction to Ledger Service's {@code POST /transactions}, used by Gateway
     * Simulator to credit deposits (type defaulted to {@code TRANSFER} server-side). Every call carries
     * {@code X-Internal-Caller: gateway-simulator}, which Ledger Service requires for any posting
     * that touches a clearing account.
     *
     * @return the created (or, on idempotent replay, previously created) transaction's id
     * @throws LedgerRejectedException           on a definitive 400/403/404/409/422 rejection
     * @throws LedgerServiceUnavailableException on anything whose outcome is unknown or transient:
     *                                            connection failure, timeout, 5xx, other 4xx, or an
     *                                            unparseable response
     */
    public UUID postTransaction(String debitAccountRef, String creditAccountRef, long amountMinor,
                                 String currency, String description, String idempotencyKey) {
        return postTransaction(debitAccountRef, creditAccountRef, amountMinor, currency, description,
                idempotencyKey, null);
    }

    /**
     * As {@link #postTransaction(String, String, long, String, String, String)}, with an explicit
     * {@code transactionType} ({@code null} lets Ledger Service default it to TRANSFER). The type is
     * part of Ledger Service's idempotency hash.
     */
    public UUID postTransaction(String debitAccountRef, String creditAccountRef, long amountMinor,
                                 String currency, String description, String idempotencyKey,
                                 String transactionType) {
        Response response;
        try {
            response = restClient.post()
                    .uri("/transactions")
                    .header("Idempotency-Key", idempotencyKey)
                    .body(new Request(debitAccountRef, creditAccountRef, amountMinor, currency, description,
                            transactionType))
                    .retrieve()
                    .body(Response.class);
        } catch (HttpClientErrorException e) {
            int status = e.getStatusCode().value();
            if (DEFINITIVE_REJECTION_STATUSES.contains(status)) {
                throw new LedgerRejectedException(status, e.getResponseBodyAsString(),
                        "Ledger Service rejected transaction with HTTP " + status
                                + " (idempotencyKey=" + idempotencyKey + "): " + e.getResponseBodyAsString(), e);
            }
            throw new LedgerServiceUnavailableException(
                    "Ledger Service returned HTTP " + status + " (idempotencyKey=" + idempotencyKey + ")", e);
        } catch (HttpServerErrorException e) {
            throw new LedgerServiceUnavailableException(
                    "Ledger Service returned HTTP " + e.getStatusCode().value()
                            + " (idempotencyKey=" + idempotencyKey + ")", e);
        } catch (ResourceAccessException e) {
            throw new LedgerServiceUnavailableException(
                    "Could not reach Ledger Service to post transaction (idempotencyKey=" + idempotencyKey + ")", e);
        } catch (RestClientResponseException e) {
            throw new LedgerServiceUnavailableException(
                    "Unexpected Ledger Service response HTTP " + e.getStatusCode().value()
                            + " (idempotencyKey=" + idempotencyKey + ")", e);
        } catch (RestClientException e) {
            throw new LedgerServiceUnavailableException(
                    "Unreadable Ledger Service response (idempotencyKey=" + idempotencyKey + ")", e);
        }

        if (response == null || response.transactionId() == null) {
            throw new LedgerServiceUnavailableException(
                    "Ledger Service response had no transactionId (idempotencyKey=" + idempotencyKey + ")");
        }
        return response.transactionId();
    }
}
