package dev.seatflow.platform.security;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import java.net.MalformedURLException;
import java.net.URI;
import java.time.Duration;
import java.util.List;

/**
 * The cached and rate-limited JWKS of the issuer, as in libs/platform/authn: a token with an unknown
 * {@code kid} cannot make us call the key server more than about once per interval, and known keys
 * keep working through a Keycloak outage of up to a day.
 */
final class SigningKeys implements JWKSource<SecurityContext> {

    private static final Duration MIN_FETCH_INTERVAL = Duration.ofSeconds(5);
    private static final Duration CACHE_LIFETIME = Duration.ofMinutes(10);
    private static final Duration REFRESH_TIMEOUT = Duration.ofSeconds(6);
    private static final Duration MAX_STALENESS = Duration.ofHours(24);

    private final JWKSource<SecurityContext> source;
    private volatile boolean fetched;

    private SigningKeys(JWKSource<SecurityContext> source) {
        this.source = source;
    }

    static SigningKeys from(String jwksUrl) {
        try {
            var retriever = new DefaultResourceRetriever(2_000, 3_000, 1 << 20);
            return new SigningKeys(JWKSourceBuilder
                    .<SecurityContext>create(URI.create(jwksUrl).toURL(), retriever)
                    .cache(CACHE_LIFETIME.toMillis(), REFRESH_TIMEOUT.toMillis())
                    .refreshAheadCache(false)
                    .rateLimited(MIN_FETCH_INTERVAL.toMillis())
                    .outageTolerant(MAX_STALENESS.toMillis())
                    .build());
        } catch (MalformedURLException e) {
            throw new IllegalStateException("seatflow.security.jwks-url is not a URL", e);
        }
    }

    @Override
    public List<JWK> get(JWKSelector selector, SecurityContext context) throws KeySourceException {
        try {
            List<JWK> keys = source.get(selector, context);
            fetched = true;
            return keys;
        } catch (RateLimitReachedException e) {
            if (fetched) {
                return List.of(); // an unknown kid: the token is invalid (401), not our outage
            }
            throw e; // no keys yet: unavailable (503)
        }
    }
}
