package com.ledger.ledgerservice.holds;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.UUID;

@Component
public class HoldsServiceClient {

    private final RestClient restClient;

    public HoldsServiceClient(@Value("${holds.base-url}") String holdsBaseUrl,
                               @Value("${holds.held-balance-timeout-ms}") long timeoutMs) {
        ClientHttpRequestFactorySettings settings = ClientHttpRequestFactorySettings.DEFAULTS
                .withConnectTimeout(Duration.ofMillis(timeoutMs))
                .withReadTimeout(Duration.ofMillis(timeoutMs));
        ClientHttpRequestFactory requestFactory = ClientHttpRequestFactories.get(settings);
        this.restClient = RestClient.builder()
                .baseUrl(holdsBaseUrl)
                .requestFactory(requestFactory)
                .build();
    }

    public long getHeldBalance(String accountRef) {
        return getHeldBalance(accountRef, null);
    }

    /**
     * @param excludeHoldId when non-null, the hold currently being captured: Holds Service then
     *                      reports the held balance minus that hold's remaining amount
     *                      ({@code ?excludeHoldId=}), so a capture is not blocked by the very
     *                      hold it is consuming (bug C5).
     */
    public long getHeldBalance(String accountRef, UUID excludeHoldId) {
        record Response(String accountRef, Long heldBalanceMinor) {
        }

        Response response;
        try {
            response = restClient.get()
                    .uri(uriBuilder -> {
                        uriBuilder.path("/accounts/{accountRef}/held-balance");
                        if (excludeHoldId != null) {
                            uriBuilder.queryParam("excludeHoldId", excludeHoldId);
                        }
                        return uriBuilder.build(accountRef);
                    })
                    .retrieve()
                    .body(Response.class);
        } catch (RestClientException e) {
            throw new HoldsServiceUnavailableException(accountRef, e);
        }
        // Fail closed: an empty body (or one without the field) must not be read as "nothing
        // held" and must not surface as an NPE/500 either -- treat it like an unreachable
        // Holds Service (503).
        if (response == null || response.heldBalanceMinor() == null) {
            throw new HoldsServiceUnavailableException(accountRef,
                    new IllegalStateException("Holds Service returned an empty held-balance response"));
        }
        return response.heldBalanceMinor();
    }
}
