package dev.seatflow.booking.pricing;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.platform.security.ServiceTokenProvider;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

class PricingConfigTest {

    private static ShowPricingPort port(String fixture) {
        return new PricingConfig().showPricingPort(fixture, Clock.systemUTC(), "http://catalog:8080",
                Duration.ofMillis(500), Duration.ofSeconds(3),
                new DefaultListableBeanFactory().getBeanProvider(ServiceTokenProvider.class),
                CircuitBreakerRegistry.ofDefaults(), BulkheadRegistry.ofDefaults());
    }

    @Test
    void pricesComeFromCatalogUnlessAFileIsNamed(@TempDir Path dir) throws IOException {
        assertThat(port("")).isInstanceOf(CatalogShowPricing.class);
        assertThat(port("  ")).isInstanceOf(CatalogShowPricing.class);
        Path file = Files.writeString(dir.resolve("p.json"), "{\"shows\":{}}");
        assertThat(port(file.toString())).isInstanceOf(FixtureShowPricing.class);
    }

    @Test
    void noPriceFileIsBundled() {
        assertThat(getClass().getResource("/pricing-fixture.json")).isNull();
    }
}
