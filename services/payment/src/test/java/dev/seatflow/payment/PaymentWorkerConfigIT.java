package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.payment.testsupport.PaymentStack;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

/** A worker that is meant to run but has no provider configuration is loud, never silently idle (review I1). */
class PaymentWorkerConfigIT {

    @Test
    void requiredWorkerWithoutProviderConfigurationFailsStartup() {
        assertThatThrownBy(() -> PaymentStack.start("--payment.worker.required=true"))
                .hasStackTraceContaining("PROVIDER_API_KEY");
    }

    @Test
    void optionalWorkerWithoutProviderConfigurationRunsAsDisabledAndSaysSo() {
        try (ConfigurableApplicationContext app = PaymentStack.start("--payment.worker.required=false")) {
            MeterRegistry meters = app.getBean(MeterRegistry.class);
            assertThat(meters.get("payment_worker_disabled").gauge().value()).isEqualTo(1.0);
        }
    }

    @Test
    void aWorkerSwitchedOffOnPurposeIsNotReportedAsDisabled() {
        try (ConfigurableApplicationContext app = PaymentStack.start("--payment.worker.schedule=false")) {
            assertThat(app.getBean(MeterRegistry.class).get("payment_worker_disabled").gauge().value()).isZero();
        }
    }

    @Test
    void aConfiguredWorkerIsNotDisabled() {
        try (ConfigurableApplicationContext app = PaymentStack.start("--provider.base-url=http://127.0.0.1:1",
                "--PROVIDER_API_KEY=k", "--provider.api-key=k", "--payment.worker.schedule=false")) {
            assertThat(app.getBean(MeterRegistry.class).get("payment_worker_disabled").gauge().value()).isZero();
        }
    }
}
