package dev.seatflow.platform.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** All three are required: a service never starts without knowing whom to trust. */
@ConfigurationProperties("seatflow.security")
public record SecurityProperties(String issuer, String jwksUrl, String audience) {

    void check() {
        if (blank(issuer) || blank(jwksUrl) || blank(audience)) {
            throw new IllegalStateException("seatflow.security.issuer, jwks-url and audience are required");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
