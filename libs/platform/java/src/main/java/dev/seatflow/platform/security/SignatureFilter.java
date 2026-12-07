package dev.seatflow.platform.security;

import dev.seatflow.platform.web.ErrorBody;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Guards the signed endpoint, failing closed: nothing passes without a positive verification. The
 * handler then reads exactly the bytes that were verified.
 */
class SignatureFilter extends OncePerRequestFilter {

    private static final Logger LOG = LoggerFactory.getLogger(SignatureFilter.class);

    private final SignedEndpoint endpoint;
    private final RequestMatcher matcher;

    SignatureFilter(SignedEndpoint endpoint, RequestMatcher matcher) {
        this.endpoint = endpoint;
        this.matcher = matcher;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !matcher.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        byte[] body = request.getInputStream().readNBytes(endpoint.maxBodyBytes() + 1);
        if (body.length > endpoint.maxBodyBytes()) {
            ErrorBody.write(response, 413, "PAYLOAD_TOO_LARGE", "request body too large");
            return;
        }
        if (!endpoint.verifier().isAuthentic(request, body.clone())) {
            LOG.warn("request signature rejected");
            ErrorBody.write(response, 401, "UNAUTHORIZED", "invalid signature");
            return;
        }
        chain.doFilter(new VerifiedBody(request, body), response);
    }

    private static final class VerifiedBody extends HttpServletRequestWrapper {

        private final byte[] body;

        VerifiedBody(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            var in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return in.read();
                }

                @Override
                public int read(byte[] target, int offset, int length) {
                    return in.read(target, offset, length);
                }

                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException();
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
