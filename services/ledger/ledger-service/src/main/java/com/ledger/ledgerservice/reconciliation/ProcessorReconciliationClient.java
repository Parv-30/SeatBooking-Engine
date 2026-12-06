package com.ledger.ledgerservice.reconciliation;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * HTTP client for the Transaction Processor's read-only
 * {@code POST /processed-events/batch-status} endpoint. Deliberately makes a plain
 * synchronous, un-transactional call: this must never be invoked from inside a Spring
 * {@code @Transactional} method, since an HTTP call that blocks (or fails) while holding a DB
 * transaction open would needlessly extend lock/connection hold time and would risk mixing
 * "the HTTP call failed" with "the surrounding transaction should roll back" in a way this
 * job's caller ({@link ReconciliationService}) is specifically structured to avoid.
 */
@Component
public class ProcessorReconciliationClient {

    public record ProcessedEventStatus(UUID outboxEventId, String status, Instant publishedAt,
                                        Instant consumedAt, int deliveryCount) {
    }

    private final RestClient restClient;

    /**
     * Connect/read timeouts are required: this runs on the shared scheduler pool (reconciliation
     * job, FX recovery sweep), and without them a hung Processor blocked that thread forever.
     */
    public ProcessorReconciliationClient(@Value("${processor.base-url}") String processorBaseUrl,
                                          @Value("${processor.connect-timeout-ms:2000}") long connectTimeoutMs,
                                          @Value("${processor.read-timeout-ms:10000}") long readTimeoutMs) {
        ClientHttpRequestFactorySettings settings = ClientHttpRequestFactorySettings.DEFAULTS
                .withConnectTimeout(Duration.ofMillis(connectTimeoutMs))
                .withReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.restClient = RestClient.builder()
                .baseUrl(processorBaseUrl)
                .requestFactory(ClientHttpRequestFactories.get(settings))
                .build();
    }

    /** The Processor's batch-status endpoint rejects (400) more than this many ids per call. */
    static final int MAX_IDS_PER_CALL = 1000;

    /** Splits {@code outboxEventIds} into calls of at most {@link #MAX_IDS_PER_CALL} ids. */
    public List<ProcessedEventStatus> batchStatus(List<UUID> outboxEventIds) {
        if (outboxEventIds == null || outboxEventIds.isEmpty()) {
            return List.of();
        }
        List<ProcessedEventStatus> all = new java.util.ArrayList<>();
        for (int from = 0; from < outboxEventIds.size(); from += MAX_IDS_PER_CALL) {
            List<UUID> chunk = outboxEventIds.subList(from, Math.min(from + MAX_IDS_PER_CALL, outboxEventIds.size()));
            List<ProcessedEventStatus> statuses = batchStatusChunk(chunk);
            if (statuses != null) {
                all.addAll(statuses);
            }
        }
        return all;
    }

    private List<ProcessedEventStatus> batchStatusChunk(List<UUID> outboxEventIds) {
        record Request(List<UUID> outboxEventIds) {}
        return restClient.post()
                .uri("/processed-events/batch-status")
                .body(new Request(outboxEventIds))
                .retrieve()
                .body(new org.springframework.core.ParameterizedTypeReference<List<ProcessedEventStatus>>() {});
    }
}
