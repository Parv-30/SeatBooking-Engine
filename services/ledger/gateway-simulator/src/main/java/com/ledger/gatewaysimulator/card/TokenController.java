package com.ledger.gatewaysimulator.card;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The only route a browser calls: card details in, a single-use token out.
 *
 * <p>The body is read and parsed here, not by {@code @RequestBody}: a parser error quotes the input,
 * and the framework would log that exception. Nothing derived from the request is ever put in an
 * error message, an exception or a log line.
 */
@RestController
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
class TokenController {

    static final String PATH = "/v1/card-tokens";
    private static final int MAX_BODY_BYTES = 2048;
    private static final Pattern CVC = Pattern.compile("[0-9]{3,4}");

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    record ErrorBody(String code, String message) {
    }

    static final ErrorBody INVALID_CARD = new ErrorBody("INVALID_CARD", "Card details are invalid");

    private record CardRequest(String number, int expiryMonth, int expiryYear, String cvc) {
        @Override
        public String toString() {
            return "CardRequest[redacted]";
        }
    }

    record TokenResponse(String token, String last4, String brand, String expiresAt) {
        @Override
        public String toString() {
            return "TokenResponse[redacted]";
        }
    }

    private final TokenService tokens;
    private final TokenRateLimiter limiter;
    private final List<byte[]> publishableKeys;

    // No fallback: without SIM_PUBLISHABLE_KEYS the application does not start.
    TokenController(TokenService tokens, TokenRateLimiter limiter,
                    @Value("${sim.publishable-keys}") String publishableKeys) {
        this.tokens = tokens;
        this.limiter = limiter;
        this.publishableKeys = Arrays.stream(publishableKeys.split(","))
                .map(String::trim)
                .filter(key -> !key.isEmpty())
                .map(key -> {
                    if (!key.startsWith("pk_test_")) {
                        throw new IllegalStateException("sim.publishable-keys: only pk_test_ keys are accepted");
                    }
                    return key.getBytes(StandardCharsets.UTF_8);
                })
                .toList();
        if (this.publishableKeys.isEmpty()) {
            throw new IllegalStateException("sim.publishable-keys is empty");
        }
    }

    @PostMapping(PATH)
    ResponseEntity<Object> create(HttpServletRequest request) {
        // Counted before the key is checked, so that guessing keys is limited too.
        if (!limiter.tryAcquire(request.getRemoteAddr())) {
            return error(HttpStatus.TOO_MANY_REQUESTS, new ErrorBody("RATE_LIMITED", "Too many requests"));
        }
        if (!knownKey(request.getHeader(HttpHeaders.AUTHORIZATION))) {
            return error(HttpStatus.UNAUTHORIZED, new ErrorBody("BAD_KEY", "Unknown publishable key"));
        }
        byte[] body;
        try {
            body = request.getContentLengthLong() > MAX_BODY_BYTES
                    ? null : request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        } catch (IOException e) {
            return error(HttpStatus.UNPROCESSABLE_CONTENT, INVALID_CARD);
        }
        if (body == null || body.length > MAX_BODY_BYTES) {
            return error(HttpStatus.CONTENT_TOO_LARGE, new ErrorBody("BODY_TOO_LARGE", "Request body is too large"));
        }
        CardRequest card = parse(body);
        if (card == null || !valid(card)) {
            return error(HttpStatus.UNPROCESSABLE_CONTENT, INVALID_CARD);
        }
        TokenService.CardToken token = tokens.create(card.number().substring(card.number().length() - 4),
                TestCards.brand(card.number()), TestCards.scenario(card.number()));
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new TokenResponse(token.token(), token.last4(), token.brand(), token.expiresAt().toString()));
    }

    private boolean knownKey(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return false;
        }
        byte[] given = authorization.substring("Bearer ".length()).getBytes(StandardCharsets.UTF_8);
        boolean known = false;
        for (byte[] key : publishableKeys) {
            known |= MessageDigest.isEqual(key, given);
        }
        return known;
    }

    /** Null for anything that is not an object with the four fields in their exact JSON types. */
    private static CardRequest parse(byte[] body) {
        try {
            JsonNode json = JSON.readTree(body);
            JsonNode number = json.path("number");
            JsonNode month = json.path("expiryMonth");
            JsonNode year = json.path("expiryYear");
            JsonNode cvc = json.path("cvc");
            if (!number.isString() || !cvc.isString() || !isInt(month) || !isInt(year)) {
                return null;
            }
            return new CardRequest(number.asString(), month.asInt(), year.asInt(), cvc.asString());
        } catch (JacksonException e) {
            return null; // the exception quotes the input: drop it
        }
    }

    private static boolean isInt(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToInt();
    }

    private static boolean valid(CardRequest card) {
        if (!Luhn.valid(card.number()) || !CVC.matcher(card.cvc()).matches()
                || card.expiryMonth() < 1 || card.expiryMonth() > 12
                || card.expiryYear() < 2000 || card.expiryYear() > 2100) {
            return false;
        }
        // A card is good through the last day of its expiry month.
        return !YearMonth.of(card.expiryYear(), card.expiryMonth()).isBefore(YearMonth.now(ZoneOffset.UTC));
    }

    private static ResponseEntity<Object> error(HttpStatus status, ErrorBody body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
