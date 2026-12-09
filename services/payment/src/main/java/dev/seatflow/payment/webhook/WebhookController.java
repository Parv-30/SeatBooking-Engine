package dev.seatflow.payment.webhook;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /v1/provider/webhooks}: reached only after the platform's signature check (no JWT). The body is the
 * exact bytes that were verified. {@code 200} is returned only after {@link WebhookHandler#handle} committed; a
 * failure anywhere is a non-2xx, so the provider redelivers. The answer is the same whether or not the payment
 * is known.
 */
@RestController
class WebhookController {

    private final WebhookHandler handler;

    WebhookController(WebhookHandler handler) {
        this.handler = handler;
    }

    @PostMapping(WebhookSecurityConfig.PATH)
    ResponseEntity<Void> receive(HttpServletRequest request) throws IOException {
        handler.handle(request.getInputStream().readAllBytes());
        return ResponseEntity.ok().build();
    }
}
