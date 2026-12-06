package com.ledger.ledgerservice.fx;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;

/**
 * Client for FX Service's {@code POST /conversions/quote}.
 *
 * <p>H6: bounded connect/read timeouts, so a hung FX Service cannot pin a request thread (or the
 * scheduler) forever. M7: failures are mapped to typed exceptions instead of leaking as 500s --
 * a 4xx from FX Service ("no rate for this pair") becomes {@link FxRateNotAvailableException}
 * (422); unreachable / timeout / 5xx / unusable body becomes {@link FxServiceUnavailableException}
 * (503).
 */
@Component
public class FxServiceClient {

    private static final long DEFAULT_CONNECT_TIMEOUT_MS = 2_000;
    private static final long DEFAULT_READ_TIMEOUT_MS = 5_000;

    private final RestClient restClient;
    private final MeterRegistry meterRegistry;

    @Autowired
    public FxServiceClient(@Value("${fx.base-url}") String fxBaseUrl,
                           @Value("${fx.connect-timeout-ms:" + DEFAULT_CONNECT_TIMEOUT_MS + "}") long connectTimeoutMs,
                           @Value("${fx.read-timeout-ms:" + DEFAULT_READ_TIMEOUT_MS + "}") long readTimeoutMs,
                           MeterRegistry meterRegistry) {
        ClientHttpRequestFactorySettings settings = ClientHttpRequestFactorySettings.DEFAULTS
                .withConnectTimeout(Duration.ofMillis(connectTimeoutMs))
                .withReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.restClient = RestClient.builder()
                .baseUrl(fxBaseUrl)
                .requestFactory(ClientHttpRequestFactories.get(settings))
                .build();
        this.meterRegistry = meterRegistry;
    }

    public FxServiceClient(String fxBaseUrl, MeterRegistry meterRegistry) {
        this(fxBaseUrl, DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS, meterRegistry);
    }

    public FxQuote lockQuote(String baseCurrency, String quoteCurrency, long amountMinor) {
        record Request(String baseCurrency, String quoteCurrency, long amountMinor) {
        }

        FxQuote quote;
        try {
            quote = restClient.post()
                    .uri("/conversions/quote")
                    .body(new Request(baseCurrency, quoteCurrency, amountMinor))
                    .retrieve()
                    .body(FxQuote.class);
        } catch (HttpClientErrorException clientError) {
            meterRegistry.counter("ledger.fx.quote.failure").increment();
            throw new FxRateNotAvailableException(baseCurrency, quoteCurrency,
                    clientError.getResponseBodyAsString());
        } catch (RestClientException e) {
            meterRegistry.counter("ledger.fx.quote.failure").increment();
            throw new FxServiceUnavailableException(
                    "FX Service quote request failed for " + baseCurrency + "/" + quoteCurrency, e);
        }

        if (quote == null || quote.quoteId() == null || quote.rateUsed() == null
                || quote.rateUsed().signum() <= 0 || quote.expiresAt() == null) {
            meterRegistry.counter("ledger.fx.quote.failure").increment();
            throw new FxServiceUnavailableException(
                    "FX Service returned an unusable quote for " + baseCurrency + "/" + quoteCurrency, null);
        }
        return quote;
    }
}
