package com.ledger.ledgerservice.testsupport;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.springframework.test.context.DynamicPropertyRegistry;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A stand-in for Keycloak in tests: a locally generated RSA key whose public JWK set is served
 * from an in-process HTTP server, so ledger-service's real {@code NimbusJwtDecoder} (signature,
 * issuer, expiry checks) runs unchanged against tokens minted here. No Keycloak needed.
 */
public final class TestJwtIssuer {

    public static final String ISSUER = "http://test-keycloak/realms/ledger";

    private final RSAKey signingKey;
    private final RSAKey foreignKey;
    private final HttpServer server;

    private TestJwtIssuer(RSAKey signingKey, RSAKey foreignKey, HttpServer server) {
        this.signingKey = signingKey;
        this.foreignKey = foreignKey;
        this.server = server;
    }

    /** Starts the JWK-set server and points {@code ledger.security.*} at it. */
    public static TestJwtIssuer start(DynamicPropertyRegistry registry) {
        try {
            RSAKey signingKey = new RSAKeyGenerator(2048).keyID("test-key").generate();
            RSAKey foreignKey = new RSAKeyGenerator(2048).keyID("test-key").generate();
            byte[] jwks = new JWKSet(signingKey.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/certs", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(jwks);
                }
            });
            server.start();
            registry.add("ledger.security.jwk-set-uri",
                    () -> "http://127.0.0.1:" + server.getAddress().getPort() + "/certs");
            registry.add("ledger.security.issuer-uri", () -> ISSUER);
            return new TestJwtIssuer(signingKey, foreignKey, server);
        } catch (IOException | JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    public String userToken(String username) {
        return token(username, List.of("user"));
    }

    public String adminToken(String username) {
        return token(username, List.of("user", "admin"));
    }

    public String token(String username, List<String> roles) {
        return sign(signingKey, baseClaims(ISSUER, Instant.now().plusSeconds(300))
                .claim("preferred_username", username)
                .claim("realm_access", Map.of("roles", roles))
                .build());
    }

    public String expiredToken(String username) {
        return sign(signingKey, baseClaims(ISSUER, Instant.now().minusSeconds(3600))
                .claim("preferred_username", username).build());
    }

    public String wrongIssuerToken(String username) {
        return sign(signingKey, baseClaims("http://evil/realms/ledger", Instant.now().plusSeconds(300))
                .claim("preferred_username", username).build());
    }

    /** Same kid, different key: the signature does not verify against the served JWK set. */
    public String foreignSignedToken(String username) {
        return sign(foreignKey, baseClaims(ISSUER, Instant.now().plusSeconds(300))
                .claim("preferred_username", username).build());
    }

    public String tokenWithoutUsername() {
        return sign(signingKey, baseClaims(ISSUER, Instant.now().plusSeconds(300))
                .claim("realm_access", Map.of("roles", List.of("user"))).build());
    }

    private static JWTClaimsSet.Builder baseClaims(String issuer, Instant expiresAt) {
        return new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(UUID.randomUUID().toString())
                .issueTime(Date.from(expiresAt.minusSeconds(600)))
                .expirationTime(Date.from(expiresAt))
                .jwtID(UUID.randomUUID().toString());
    }

    private static String sign(RSAKey key, JWTClaimsSet claims) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    public void stop() {
        server.stop(0);
    }
}
