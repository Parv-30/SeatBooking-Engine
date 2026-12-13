package dev.seatflow.platform.security;

import static dev.seatflow.platform.testsupport.TestWebApp.send;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.platform.testsupport.TestIssuer;
import dev.seatflow.platform.testsupport.TestWebApp;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

class ResourceServerTest {

    static final String SIGNATURE = "good-signature";

    /** What a service may add: narrower rules and the one signed endpoint. */
    @Configuration(proxyBeanMethods = false)
    static class ServiceRules {
        @Bean
        AccessRule bookingOnly() {
            return AccessRule.callers(HttpMethod.GET, "/internal/v1/booking-only", "seatflow-booking");
        }

        @Bean
        AccessRule supportReports() {
            return AccessRule.roles(HttpMethod.GET, "/v1/reports", "support");
        }

        /** Tries to widen /admin/**; it must have no such effect. */
        @Bean
        AccessRule wideningAdmin() {
            return AccessRule.roles(null, "/admin/**", "customer", "admin");
        }

        /** Tries to widen /internal/**; it must have no such effect. */
        @Bean
        AccessRule widening() {
            return AccessRule.roles(null, "/internal/**", "customer", "service");
        }

        @Bean
        SignedEndpoint webhook() {
            return new SignedEndpoint(HttpMethod.POST, "/v1/provider/webhooks",
                    (request, body) -> SIGNATURE.equals(request.getHeader("X-Test-Signature")) && body.length > 0);
        }
    }

    /** A service that opens public reference data to anonymous reads. */
    @Configuration(proxyBeanMethods = false)
    static class PublicRoutes {
        @Bean
        PublicRead openThings() {
            return new PublicRead("/v1/things/**");
        }

        @Bean
        PublicRead openReports() {
            return new PublicRead("/v1/reports");
        }

        /** An access rule on a public path still holds. */
        @Bean
        AccessRule supportReports() {
            return AccessRule.roles(HttpMethod.GET, "/v1/reports", "support");
        }
    }

    private static TestIssuer issuer;
    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void start() {
        issuer = new TestIssuer();
        app = TestWebApp.start(new Class<?>[] {ServiceRules.class}, issuer.securityProperties());
    }

    @AfterAll
    static void stop() {
        app.close();
        issuer.close();
    }

    private static int status(String path, String token) {
        return token == null
                ? send(app, "GET", path, null).statusCode()
                : send(app, "GET", path, null, "Authorization", "Bearer " + token).statusCode();
    }

    private static int signed(String method, String path, String body, String signature) {
        return send(app, method, path, body, "X-Test-Signature", signature).statusCode();
    }

    @Test
    void acceptsValidRs256AndEs256Tokens() {
        assertThat(status("/v1/things/1", issuer.token("customer"))).isEqualTo(200);
        assertThat(status("/v1/things/1", issuer.es256(TestIssuer.claims("customer").build()))).isEqualTo(200);
    }

    static Stream<String> rejected() {
        return Stream.of("expired", "wrong audience", "wrong issuer", "no expiry", "no subject", "unsigned",
                "HS256 with the public key", "RS512", "unknown kid", "garbage");
    }

    @ParameterizedTest
    @MethodSource("rejected")
    void rejects(String kind) {
        var claims = TestIssuer.claims("customer").build();
        String token = switch (kind) {
            case "expired" -> issuer.token(
                    c -> c.expirationTime(Date.from(Instant.now().minusSeconds(120))), "customer");
            case "wrong audience" -> issuer.token(c -> c.audience(List.of("someone-else")), "customer");
            case "wrong issuer" -> issuer.token(c -> c.issuer("http://evil.test"), "customer");
            case "no expiry" -> issuer.token(c -> c.expirationTime(null), "customer");
            case "no subject" -> issuer.token(c -> c.subject(null), "customer");
            case "unsigned" -> issuer.unsigned(claims);
            case "HS256 with the public key" -> issuer.hs256WithPublicKey(claims);
            case "RS512" -> issuer.rs512(claims);
            case "unknown kid" -> issuer.rs256(claims, "no-such-key");
            default -> "not.a.jwt";
        };
        assertThat(status("/v1/things/1", token)).isEqualTo(401);
    }

    @Test
    void internalPathsNeedTheServiceRoleEvenWithAWideningRule() {
        assertThat(status("/internal/v1/probe", null)).isEqualTo(401);
        assertThat(status("/internal/v1/probe", issuer.token("customer"))).isEqualTo(403);
        assertThat(status("/internal/v1/probe", issuer.token("admin"))).isEqualTo(403);
        assertThat(status("/internal/v1/probe", issuer.token("service"))).isEqualTo(200);
    }

    @Test
    void anInternalRuleCanRequireTheCaller() {
        String right = issuer.token(c -> c.claim("azp", "seatflow-booking"), "service");
        String wrong = issuer.token(c -> c.claim("azp", "seatflow-notification"), "service");
        String customer = issuer.token(c -> c.claim("azp", "seatflow-booking"), "customer");
        assertThat(status("/internal/v1/booking-only", right)).isEqualTo(200);
        assertThat(status("/internal/v1/booking-only", wrong)).isEqualTo(403);
        assertThat(status("/internal/v1/booking-only", issuer.token("service"))).isEqualTo(403);
        assertThat(status("/internal/v1/booking-only", customer)).isEqualTo(403);
    }

    @Test
    void anAddedRoleRuleNarrows() {
        assertThat(status("/v1/reports", issuer.token("customer"))).isEqualTo(403);
        assertThat(status("/v1/reports", issuer.token("support"))).isEqualTo(200);
    }

    @Test
    void adminPathsNeedTheAdminRoleByDefault() {
        assertThat(status("/admin/v1/probe", issuer.token("customer"))).isEqualTo(403);
        assertThat(status("/admin/v1/probe", issuer.token("support"))).isEqualTo(403);
        assertThat(status("/admin/v1/probe", issuer.token("admin"))).isEqualTo(200);
        // Without any rule at all.
        try (var plain = TestWebApp.start(new Class<?>[0], issuer.securityProperties())) {
            assertThat(send(plain, "GET", "/admin/v1/probe", null,
                    "Authorization", "Bearer " + issuer.token("customer")).statusCode()).isEqualTo(403);
        }
    }

    /** Spring MVC answers HEAD with the GET handler. */
    @Test
    void aGetRuleAlsoCoversHead() {
        assertThat(head("/v1/reports", issuer.token("customer"))).isEqualTo(403);
        assertThat(head("/v1/reports", issuer.token("support"))).isEqualTo(200);
        String wrong = issuer.token(c -> c.claim("azp", "seatflow-notification"), "service");
        String right = issuer.token(c -> c.claim("azp", "seatflow-booking"), "service");
        assertThat(head("/internal/v1/booking-only", wrong)).isEqualTo(403);
        assertThat(head("/internal/v1/booking-only", right)).isEqualTo(200);
    }

    @Test
    void aPublicReadOpensGetAndHeadOnlyOnItsOwnPath() {
        try (var open = TestWebApp.start(new Class<?>[] {PublicRoutes.class}, issuer.securityProperties())) {
            assertThat(send(open, "GET", "/v1/things/1", null).statusCode()).isEqualTo(200);
            assertThat(send(open, "HEAD", "/v1/things/1", null).statusCode()).isEqualTo(200);
            assertThat(send(open, "GET", "/v1/things/none/here", null).statusCode()).isEqualTo(404);
            for (String method : List.of("POST", "PUT", "PATCH", "DELETE", "OPTIONS")) {
                assertThat(send(open, method, "/v1/things/1", null).statusCode()).as(method).isEqualTo(401);
            }
            assertThat(send(open, "POST", "/v1/things", "{}").statusCode()).isEqualTo(401);
            for (String path : List.of("/v1/boom", "/v1/other", "/v1/thingsx", "/internal/v1/probe",
                    "/admin/v1/probe", "/actuator/env")) {
                assertThat(send(open, "GET", path, null).statusCode()).as(path).isEqualTo(401);
            }
            // A token that is sent is still checked.
            assertThat(send(open, "GET", "/v1/things/1", null, "Authorization", "Bearer not.a.jwt").statusCode())
                    .isEqualTo(401);
            assertThat(send(open, "GET", "/v1/things/1", null,
                    "Authorization", "Bearer " + issuer.token("customer")).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void aPublicReadNeverWidensAnAccessRule() {
        try (var open = TestWebApp.start(new Class<?>[] {PublicRoutes.class}, issuer.securityProperties())) {
            assertThat(send(open, "GET", "/v1/reports", null).statusCode()).isEqualTo(401);
            assertThat(send(open, "HEAD", "/v1/reports", null).statusCode()).isEqualTo(401);
            assertThat(send(open, "GET", "/v1/reports", null,
                    "Authorization", "Bearer " + issuer.token("customer")).statusCode()).isEqualTo(403);
        }
    }

    /** Opt-in: a service that declares nothing behaves as before. */
    @Test
    void withoutAPublicReadEveryRouteNeedsAToken() {
        assertThat(status("/v1/things/1", null)).isEqualTo(401);
        try (var plain = TestWebApp.start(new Class<?>[0], issuer.securityProperties())) {
            assertThat(send(plain, "GET", "/v1/things/1", null).statusCode()).isEqualTo(401);
            assertThat(send(plain, "HEAD", "/v1/things/1", null).statusCode()).isEqualTo(401);
        }
    }

    @Test
    void onlyVersionedPathsWithALiteralFirstSegmentCanBeOpened() {
        for (String path : List.of("/internal/v1/x", "/admin/x", "/actuator/health", "/**", "/v1", "/v1/", "/v1/**",
                "/v1/*", "/v1/{area}/x", "/v1/th*", "/v2/x", "x", "")) {
            assertThatThrownBy(() -> new PublicRead(path)).as(path).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new PublicRead(null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new PublicRead("/v1/shows/**").path()).isEqualTo("/v1/shows/**");
    }

    private static int head(String path, String token) {
        return send(app, "HEAD", path, null, "Authorization", "Bearer " + token).statusCode();
    }

    @Test
    void metricsNeedNoTokenButOtherActuatorPathsDo() {
        try (var exposed = TestWebApp.start(new Class<?>[0], with(issuer.securityProperties(),
                "management.endpoints.web.exposure.include=health,prometheus,env"))) {
            assertThat(send(exposed, "GET", "/actuator/prometheus", null).statusCode()).isEqualTo(200);
            assertThat(send(exposed, "POST", "/actuator/prometheus", null).statusCode()).isEqualTo(401);
            assertThat(send(exposed, "GET", "/actuator/env", null).statusCode()).isEqualTo(401);
        }
    }

    private static String[] with(String[] properties, String extra) {
        var all = new java.util.ArrayList<>(List.of(properties));
        all.add(extra);
        return all.toArray(String[]::new);
    }

    @Test
    void unknownKeyIdsDoNotDriveTheKeyServer() {
        try (var other = new TestIssuer();
                var fresh = TestWebApp.start(new Class<?>[0], other.securityProperties())) {
            String good = other.token("customer");
            assertThat(send(fresh, "GET", "/v1/things/1", null, "Authorization", "Bearer " + good).statusCode())
                    .isEqualTo(200);
            for (int i = 0; i < 20; i++) {
                String token = other.rs256(TestIssuer.claims("customer").build(), "random-" + i);
                assertThat(send(fresh, "GET", "/v1/things/1", null, "Authorization", "Bearer " + token)
                        .statusCode()).as("request " + i).isEqualTo(401);
            }
            assertThat(other.jwksFetches()).isLessThanOrEqualTo(4);
            assertThat(send(fresh, "GET", "/v1/things/1", null, "Authorization", "Bearer " + good).statusCode())
                    .isEqualTo(200);
        }
    }

    @Test
    void theSignedEndpointNeedsAValidSignatureInsteadOfAToken() {
        var ok = send(app, "POST", "/v1/provider/webhooks", "{\"id\":\"1\"}", "X-Test-Signature", SIGNATURE);
        assertThat(ok.statusCode()).isEqualTo(200);
        // The controller receives the same bytes that were verified.
        assertThat(ok.body()).isEqualTo("{\"id\":\"1\"}");

        assertThat(signed("POST", "/v1/provider/webhooks", "{}", "bad")).isEqualTo(401);
        assertThat(send(app, "POST", "/v1/provider/webhooks", "{}").statusCode()).isEqualTo(401);
        // A valid JWT does not replace the signature.
        assertThat(send(app, "POST", "/v1/provider/webhooks", "{}",
                "Authorization", "Bearer " + issuer.token("admin")).statusCode()).isEqualTo(401);
    }

    @Test
    void theSignedEndpointRefusesAnOversizedBody() {
        assertThat(signed("POST", "/v1/provider/webhooks", "x".repeat(16 * 1024 + 1), SIGNATURE)).isEqualTo(413);
    }

    @Test
    void theExemptionCoversExactlyOneMethodAndPath() {
        for (String path : List.of("/v1/provider/other", "/v1/provider/webhooks/", "/v1/provider/webhooks/x")) {
            assertThat(signed("POST", path, "{}", SIGNATURE)).as(path).isEqualTo(401);
        }
        assertThat(signed("PUT", "/v1/provider/webhooks", "{}", SIGNATURE)).isEqualTo(401);
    }

    @Test
    void unreachableSigningKeysStay503WhileRateLimited() {
        try (var down = TestWebApp.start(new Class<?>[0],
                "seatflow.security.issuer=" + TestIssuer.ISSUER,
                "seatflow.security.jwks-url=http://127.0.0.1:1/jwks",
                "seatflow.security.audience=" + TestIssuer.AUDIENCE)) {
            for (int i = 0; i < 5; i++) {
                assertThat(send(down, "GET", "/v1/things/1", null,
                        "Authorization", "Bearer " + issuer.token("customer")).statusCode()).isEqualTo(503);
            }
        }
    }

    @Test
    void unreachableSigningKeysGive503() {
        try (var down = TestWebApp.start(new Class<?>[0],
                "seatflow.security.issuer=" + TestIssuer.ISSUER,
                "seatflow.security.jwks-url=http://127.0.0.1:1/jwks",
                "seatflow.security.audience=" + TestIssuer.AUDIENCE)) {
            var response = send(down, "GET", "/v1/things/1", null,
                    "Authorization", "Bearer " + issuer.token("customer"));
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.body()).contains("AUTH_UNAVAILABLE");
        }
    }
}
