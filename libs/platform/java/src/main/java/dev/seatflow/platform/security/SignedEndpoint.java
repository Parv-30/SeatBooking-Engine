package dev.seatflow.platform.security;

import java.util.regex.Pattern;
import org.springframework.http.HttpMethod;

/**
 * The single exemption from JWT authentication: one exact method and path that is authenticated by
 * a request signature instead. Declared as a bean; only Payment uses it, for the provider webhook.
 */
public record SignedEndpoint(HttpMethod method, String path, RequestSignatureVerifier verifier, int maxBodyBytes) {

    private static final int DEFAULT_MAX_BODY_BYTES = 16 * 1024;
    private static final Pattern EXACT_PATH = Pattern.compile("(/[A-Za-z0-9_-]+)+");
    private static final Pattern PROTECTED_AREA = Pattern.compile("/(internal|admin|actuator)(/.*)?");

    public SignedEndpoint {
        if (method == null) {
            throw new IllegalArgumentException("a signed endpoint needs one HTTP method");
        }
        if (verifier == null) {
            throw new IllegalArgumentException("a signed endpoint needs a signature verifier");
        }
        if (path == null || !EXACT_PATH.matcher(path).matches() || PROTECTED_AREA.matcher(path).matches()) {
            throw new IllegalArgumentException("a signed endpoint needs an exact path outside protected areas");
        }
        if (maxBodyBytes <= 0) {
            throw new IllegalArgumentException("maxBodyBytes must be positive");
        }
    }

    public SignedEndpoint(HttpMethod method, String path, RequestSignatureVerifier verifier) {
        this(method, path, verifier, DEFAULT_MAX_BODY_BYTES);
    }
}
