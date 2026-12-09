package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.Webhooks;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

/** Without PROVIDER_WEBHOOK_SECRETS the endpoint fails closed: every delivery is 401, whatever it is signed with. */
class WebhookDisabledIT {

    @Test
    void emptySecretsRefuseEveryWebhook() throws Exception {
        try (ConfigurableApplicationContext app = PaymentStack.start("--payment.worker.required=false")) {
            byte[] body = Webhooks.succeeded(UUID.randomUUID(), UUID.randomUUID(), 45000).getBytes(StandardCharsets.UTF_8);
            long now = Instant.now().getEpochSecond();
            assertThat(Webhooks.post(app, body, Webhooks.sign(Webhooks.SECRET, now, body)).status()).isEqualTo(401);
            assertThat(Webhooks.post(app, body, Webhooks.sign("another-secret", now, body)).status()).isEqualTo(401);
            assertThat(Webhooks.post(app, body, null).status()).isEqualTo(401);
        }
    }
}
