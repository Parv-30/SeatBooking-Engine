package dev.seatflow.booking.pricing;

import dev.seatflow.platform.security.ServiceTokenProvider;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Prices come from Catalog, unless a pricing file is named (end-to-end and load tests). Never both. */
@Configuration
class PricingConfig {

    private static final Logger LOG = LoggerFactory.getLogger(PricingConfig.class);

    @Bean
    ShowPricingPort showPricingPort(@Value("${booking.pricing.fixture:}") String fixture, Clock clock,
            @Value("${catalog.base-url}") String baseUrl,
            @Value("${catalog.connect-timeout}") Duration connectTimeout,
            @Value("${catalog.read-timeout}") Duration readTimeout,
            ObjectProvider<ServiceTokenProvider> tokens, CircuitBreakerRegistry breakers, BulkheadRegistry bulkheads) {
        if (fixture.isBlank()) {
            return new CatalogShowPricing(baseUrl, connectTimeout, readTimeout, tokens,
                    breakers.circuitBreaker(CatalogShowPricing.INSTANCE),
                    bulkheads.bulkhead(CatalogShowPricing.INSTANCE));
        }
        LOG.atWarn().log("prices come from the pricing fixture file, not from Catalog: for tests only");
        return new FixtureShowPricing(fixture, clock);
    }
}
