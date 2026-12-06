package com.ledger.ledgerservice.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * Verifies the Keycloak access token the API gateway forwards (signature against the realm's
 * JWK set, issuer, and the default exp/nbf checks).
 *
 * <p>The JWK set is fetched lazily on the first token decoded (and cached / refreshed by
 * Nimbus on an unknown {@code kid}), so ledger-service starts and serves internal traffic even
 * when Keycloak is down. This is NOT a Spring Security filter chain (only
 * spring-security-oauth2-jose is on the classpath): endpoints remain open to internal callers and
 * the authorization rules are explicit per-controller checks via {@link CallerContext} and
 * {@link AccountAccessGuard}.
 */
@Configuration
public class SecurityConfig {

    @Bean
    public JwtDecoder ledgerJwtDecoder(@Value("${ledger.security.jwk-set-uri}") String jwkSetUri,
                                       @Value("${ledger.security.issuer-uri}") String issuerUri) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuerUri));
        return decoder;
    }
}
