package dev.seatflow.platform.admin;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class RecentLoginTest {

    private static JwtAuthenticationToken signedIn(Long authTime) {
        Jwt.Builder jwt = Jwt.withTokenValue("t").header("alg", "RS256").subject("admin");
        if (authTime != null) {
            jwt.claim("auth_time", authTime);
        }
        return new JwtAuthenticationToken(jwt.build());
    }

    @Test
    void aSignInOfTheLastFiveMinutesPasses() {
        assertThatCode(() -> RecentLogin.require(signedIn(Instant.now().getEpochSecond() - 200)))
                .doesNotThrowAnyException();
    }

    @Test
    void anOlderOrUnknownSignInIsRefused() {
        for (Long at : new Long[] {Instant.now().getEpochSecond() - 301, null}) {
            assertThatThrownBy(() -> RecentLogin.require(signedIn(at))).isInstanceOf(ApiException.class)
                    .hasMessage("REAUTH_REQUIRED");
        }
    }
}
