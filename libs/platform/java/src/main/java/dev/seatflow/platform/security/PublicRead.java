package dev.seatflow.platform.security;

import java.util.regex.Pattern;

/**
 * A route a service declares open to anonymous {@code GET} and {@code HEAD}: public reference data only, nothing
 * that belongs to a user. Every other method on it still needs a token. A request that does carry a token has it
 * validated as anywhere else, and a path that an {@link AccessRule} matches is not opened.
 *
 * @param path a path pattern under {@code /v1/} whose first segment after it is literal, such as
 *     {@code /v1/shows/**}
 */
public record PublicRead(String path) {

    private static final Pattern OPENABLE = Pattern.compile("/v1/[A-Za-z0-9_-]+(/.*)?");

    public PublicRead {
        if (path == null || !OPENABLE.matcher(path).matches()) {
            throw new IllegalArgumentException("a public read path is /v1/<name>, optionally followed by more");
        }
    }
}
