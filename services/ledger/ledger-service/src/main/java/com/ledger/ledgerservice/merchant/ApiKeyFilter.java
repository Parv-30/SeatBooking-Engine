package com.ledger.ledgerservice.merchant;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;

/**
 * Authenticates {@code /v1/**} with {@code Authorization: Bearer sk_test_<keyId>_<secret>}.
 * What counts as {@code /v1} is decided by {@link RequestRoots}, on the path Spring routes on as
 * well as the container's. Neither the header nor the key is ever logged.
 */
@Component
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class ApiKeyFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final byte[] UNAUTHORIZED_BODY =
            "{\"code\":\"BAD_KEY\",\"message\":\"Missing or invalid API key\"}".getBytes(StandardCharsets.UTF_8);

    private record ActiveKey(String merchantId, String secretSha256) {
    }

    private final JdbcTemplate jdbc;

    public ApiKeyFilter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !RequestRoots.isUnder(request, Set.of("v1"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<MerchantContext> merchant = authenticate(request.getHeader(HttpHeaders.AUTHORIZATION));
        if (merchant.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json");
            response.setContentLength(UNAUTHORIZED_BODY.length);
            response.getOutputStream().write(UNAUTHORIZED_BODY);
            return;
        }
        request.setAttribute(MerchantContext.REQUEST_ATTRIBUTE, merchant.get());
        chain.doFilter(request, response);
    }

    private Optional<MerchantContext> authenticate(String header) {
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            return Optional.empty();
        }
        String presented = header.substring(BEARER_PREFIX.length());
        String[] parts = presented.split("_", 4);
        if (parts.length != 4 || !parts[0].equals("sk") || !parts[1].equals("test")) {
            return Optional.empty();
        }
        Optional<ActiveKey> key = findActive(parts[2]);
        byte[] given = sha256(presented);
        // An unknown id is compared too, so both refusals take the same path.
        byte[] stored = key.map(k -> HexFormat.of().parseHex(k.secretSha256())).orElse(new byte[32]);
        if (!MessageDigest.isEqual(given, stored) || key.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new MerchantContext(key.get().merchantId()));
    }

    private Optional<ActiveKey> findActive(String keyId) {
        return jdbc.query(
                "SELECT merchant_id, secret_sha256 FROM merchant_api_key WHERE key_id = ? AND status = 'ACTIVE'",
                (rs, row) -> new ActiveKey(rs.getString(1), rs.getString(2)), keyId)
                .stream().findFirst();
    }

    static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
