package dev.seatflow.platform.security;

import static dev.seatflow.platform.testsupport.TestWebApp.send;
import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.platform.testsupport.TestIssuer;
import dev.seatflow.platform.testsupport.TestWebApp;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** project-rules.md section 10: denied admin requests are audited. */
class AdminDenialAuditTest {

    private static final List<AdminDenial> DENIALS = new CopyOnWriteArrayList<>();

    @Configuration(proxyBeanMethods = false)
    static class Recording {
        @Bean
        AdminDenialAudit recordingAudit() {
            return DENIALS::add;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Failing {
        @Bean
        AdminDenialAudit failingAudit() {
            return denial -> {
                if (denial.method().equals("HEAD")) {
                    throw new AssertionError("an Error from the audit");
                }
                throw new IllegalStateException("audit store down");
            };
        }
    }

    private static TestIssuer issuer;
    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void start() {
        issuer = new TestIssuer();
        app = TestWebApp.start(new Class<?>[] {Recording.class}, issuer.securityProperties());
    }

    @AfterAll
    static void stop() {
        app.close();
        issuer.close();
    }

    @BeforeEach
    void clear() {
        DENIALS.clear();
    }

    private static HttpResponse<String> call(
            ConfigurableApplicationContext target, String method, String path, String token) {
        return send(target, method, path, null,
                "Authorization", "Bearer " + token, "X-Correlation-Id", "deny-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD", "POST", "DELETE"})
    void aDeniedAdminRequestIsReported(String method) {
        String token = issuer.token("support", "customer");

        assertThat(call(app, method, "/admin/v1/probe?email=a@b.test", token).statusCode()).isEqualTo(403);

        // Exactly these fields: no query string, header, token or body.
        assertThat(DENIALS).containsExactly(new AdminDenial(
                "user-1", Set.of("support", "customer"), method, "/admin/v1/probe", "deny-1"));
    }

    @Test
    void anEncodedAdminPathIsStillAnAdminPath() {
        assertThat(call(app, "GET", "/%61dmin/v1/probe", issuer.token("customer")).statusCode()).isEqualTo(403);
        assertThat(DENIALS).hasSize(1);
    }

    @Test
    void nothingElseIsReported() {
        assertThat(call(app, "GET", "/admin/v1/probe", issuer.token("admin")).statusCode()).isEqualTo(200);
        assertThat(call(app, "GET", "/internal/v1/probe", issuer.token("customer")).statusCode()).isEqualTo(403);
        // No valid token: logged and counted only (RFC 0002 section 10).
        assertThat(send(app, "GET", "/admin/v1/probe", null).statusCode()).isEqualTo(401);
        assertThat(call(app, "GET", "/admin/v1/probe", "not.a.jwt").statusCode()).isEqualTo(401);
        assertThat(DENIALS).isEmpty();
    }

    @Test
    void aFailingAuditLeavesThe403Unchanged() {
        try (var failing = TestWebApp.start(new Class<?>[] {Failing.class}, issuer.securityProperties())) {
            var response = call(failing, "GET", "/admin/v1/probe", issuer.token("customer"));
            assertThat(response.statusCode()).isEqualTo(403);
            assertThat(response.body()).isEqualTo("{\"code\":\"FORBIDDEN\",\"message\":\"access denied\"}");
            assertThat(call(failing, "HEAD", "/admin/v1/probe", issuer.token("customer")).statusCode())
                    .isEqualTo(403);
        }
    }
}
