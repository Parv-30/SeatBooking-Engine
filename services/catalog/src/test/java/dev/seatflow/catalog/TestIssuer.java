package dev.seatflow.catalog;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

/** A JWKS endpoint on localhost and a token minter; the small part of the platform's test issuer needed here. */
final class TestIssuer implements AutoCloseable {

    private static final String ISSUER = "http://issuer.test/realms/seatflow";

    private final RSAKey key;
    private final HttpServer server;

    TestIssuer() throws IOException, JOSEException {
        key = new RSAKeyGenerator(2048).keyID("rsa-1").keyUse(KeyUse.SIGNATURE).generate();
        byte[] jwks = new JWKSet(List.of(key.toPublicJWK())).toString().getBytes(StandardCharsets.UTF_8);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, jwks.length);
            exchange.getResponseBody().write(jwks);
            exchange.close();
        });
        server.start();
    }

    /** Application arguments that make the service trust this issuer. */
    String[] arguments() {
        return new String[] {
            "--KEYCLOAK_ISSUER=" + ISSUER,
            "--KEYCLOAK_JWKS_URL=http://127.0.0.1:" + server.getAddress().getPort() + "/jwks"
        };
    }

    /** A token of a sign-in that just happened. */
    String token(String role, String azp) throws JOSEException {
        return token(role, azp, Instant.now());
    }

    /** As above, signed in at {@code signedIn}: a refreshed token keeps that time. */
    String token(String role, String azp, Instant signedIn) throws JOSEException {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience("seatflow-api")
                .subject("user-1")
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .claim("azp", azp)
                .claim("auth_time", signedIn.getEpochSecond())
                .claim("realm_access", Map.of("roles", List.of(role)))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
