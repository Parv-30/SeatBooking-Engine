package dev.seatflow.payment.webhook;

import dev.seatflow.platform.security.SignedEndpoint;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/**
 * The only way the webhook signature is checked: one {@link SignedEndpoint} bean, which the platform enforces
 * before the controller runs (401 on a bad or stale signature, 413 above 16 KB, over the raw bytes). No servlet
 * filter and no SecurityFilterChain here: the platform's start-up check would refuse them.
 */
@Configuration
class WebhookSecurityConfig {

    static final String PATH = "/v1/provider/webhooks";
    static final String HEADER = "X-Ledger-Signature";
    private static final Logger LOG = LoggerFactory.getLogger(WebhookSecurityConfig.class);

    @Bean
    SignatureVerifier providerSignatureVerifier(@Value("${provider.webhook-secrets:}") String secrets) {
        SignatureVerifier verifier = SignatureVerifier.fromCsv(secrets);
        if (!verifier.configured()) {
            LOG.atError().addKeyValue("alert", true)
                    .log("PROVIDER_WEBHOOK_SECRETS is empty: every provider webhook will be refused");
        }
        return verifier;
    }

    @Bean
    SignedEndpoint providerWebhookEndpoint(SignatureVerifier verifier, MeterRegistry meters) {
        Counter rejected = Counter.builder("payment_webhook_signature_rejected_total").register(meters);
        return new SignedEndpoint(HttpMethod.POST, PATH, (request, rawBody) -> {
            boolean ok = verifier.verify(request.getHeader(HEADER), rawBody, Instant.now());
            if (!ok) {
                rejected.increment();
            }
            return ok;
        });
    }
}
