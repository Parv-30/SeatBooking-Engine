package dev.seatflow.platform.admin;

import java.time.Duration;
import java.time.Instant;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * A sensitive admin action needs a sign-in of the last five minutes ({@code auth_time}; a refreshed token keeps the
 * time of the sign-in). Call it inside {@link AdminGuard#run}, so a refusal is audited.
 */
public final class RecentLogin {

    private static final Duration MAX_AGE = Duration.ofMinutes(5);

    private RecentLogin() {}

    public static void require(Authentication auth) {
        if (auth instanceof JwtAuthenticationToken token
                && token.getToken().getClaim("auth_time") instanceof Number at
                && Instant.ofEpochSecond(at.longValue()).isAfter(Instant.now().minus(MAX_AGE))) {
            return;
        }
        throw new ApiException(403, "REAUTH_REQUIRED");
    }
}
