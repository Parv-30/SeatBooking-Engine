package dev.seatflow.platform.security;

import jakarta.servlet.http.HttpServletRequest;

/** Authenticates a request of the signed endpoint from its headers and raw bytes, before parsing. */
@FunctionalInterface
public interface RequestSignatureVerifier {

    boolean isAuthentic(HttpServletRequest request, byte[] rawBody);
}
