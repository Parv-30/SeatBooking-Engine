package dev.seatflow.platform.security;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.platform.testsupport.TestIssuer;
import dev.seatflow.platform.testsupport.TestWebApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;
import org.springframework.security.web.SecurityFilterChain;

class SignedEndpointStartupTest {

    @Configuration(proxyBeanMethods = false)
    static class NoVerifier {
        @Bean
        SignedEndpoint webhook() {
            return new SignedEndpoint(HttpMethod.POST, "/v1/provider/webhooks", null);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class TwoExemptions {
        @Bean
        SignedEndpoint first() {
            return new SignedEndpoint(HttpMethod.POST, "/v1/provider/webhooks", (r, b) -> true);
        }

        @Bean
        SignedEndpoint second() {
            return new SignedEndpoint(HttpMethod.POST, "/v1/provider/other", (r, b) -> true);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class SecondChain {
        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        SecurityFilterChain open(HttpSecurity http) throws Exception {
            return http.securityMatcher("/v1/**")
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                    .build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Ignoring {
        @Bean
        WebSecurityCustomizer ignore() {
            return web -> web.ignoring().requestMatchers("/internal/**");
        }
    }

    @Test
    void aServiceCannotAddAFilterChain() {
        assertStartupFails(SecondChain.class, "may not declare its own SecurityFilterChain");
    }

    @Test
    void aServiceCannotSwitchSecurityOffForAPath() {
        assertStartupFails(Ignoring.class, "may not declare its own SecurityFilterChain");
    }

    private static void assertStartupFails(Class<?> config, String message) {
        try (var issuer = new TestIssuer()) {
            assertThatThrownBy(() -> TestWebApp.start(new Class<?>[] {config}, issuer.securityProperties()))
                    .hasStackTraceContaining(message);
        }
    }

    @Test
    void isRejectedAtStartupWithoutASignatureVerifier() {
        assertStartupFails(NoVerifier.class, "signature verifier");
    }

    @Test
    void onlyOneExemptionIsAllowed() {
        assertStartupFails(TwoExemptions.class, "one signed endpoint");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/v1/provider/**", "/v1/*", "/v1/things/{id}", "/internal/v1/hooks", "/admin/v1/hooks",
        "v1/hooks", "/v1/hooks?x", "/actuator/health"
    })
    void thePathMustBeExactAndOutsideProtectedAreas(String path) {
        assertThatThrownBy(() -> new SignedEndpoint(HttpMethod.POST, path, (r, b) -> true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theMethodIsRequired() {
        assertThatThrownBy(() -> new SignedEndpoint(null, "/v1/hooks", (r, b) -> true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void securityPropertiesAreRequired() {
        assertThatThrownBy(() -> TestWebApp.start(new Class<?>[0]))
                .hasStackTraceContaining("seatflow.security");
    }
}
