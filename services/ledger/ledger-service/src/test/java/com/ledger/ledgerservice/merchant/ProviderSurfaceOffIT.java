package com.ledger.ledgerservice.merchant;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Default properties, no merchant variables: the standalone stack and the legacy tests. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ProviderSurfaceOffIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.4")
            .withDatabaseName("ledger_db")
            .withUsername("ledger")
            .withPassword("ledger");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @LocalServerPort int port;
    @Autowired ApplicationContext context;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    @Test
    void thereIsNoProviderSurface() {
        assertThat(context.getBeanNamesForType(ApiKeyFilter.class)).isEmpty();
        assertThat(context.getBeanNamesForType(MerchantBootstrap.class)).isEmpty();
        assertThat(context.getBeanNamesForType(ProviderErrorHandler.class)).isEmpty();
        assertThat(mappings.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getPatternValues().stream()))
                .noneMatch(pattern -> pattern.startsWith("/v1"));
        assertThat(MerchantTestSupport.send(port, "GET", "/v1/test-probe", Map.of(), null).statusCode())
                .isEqualTo(404);
    }

    @Test
    void theLegacyApiIsOnByDefault() {
        assertThat(MerchantTestSupport.send(port, "GET", "/accounts", Map.of(), null).statusCode()).isEqualTo(200);
    }
}
