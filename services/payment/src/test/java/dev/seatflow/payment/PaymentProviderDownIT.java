package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.WorkerFixture;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.io.IOException;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The provider is down, slow, or back: payments stay UNKNOWN, are resent with the same key, or resolved (RFC 12.2). */
class PaymentProviderDownIT {

    private static WorkerFixture f;

    @BeforeAll
    static void start() throws IOException {
        f = new WorkerFixture("--provider.read-timeout=400ms");
    }

    @AfterAll
    static void stop() {
        f.close();
    }

    @BeforeEach
    void clean() throws IOException {
        f.park();
        f.stub.up();
        f.stub.delay(0);
        f.app.getBean(CircuitBreakerRegistry.class).circuitBreaker("provider").reset();
    }

    @Test
    void providerDownLeavesUnknownThenResendsWithTheSameKeyBeforePayBy() throws IOException {
        UUID payment = f.initiated();
        UUID booking = f.bookingOf(payment);
        f.stub.down();

        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("UNKNOWN");
        assertThat(f.failureCode(payment)).isNull();
        assertThat(f.events("PaymentOutcomeUnknown", payment)).isEqualTo(1);
        assertThat(f.events("PaymentFailed", payment)).isZero();

        // still down: it stays unknown, however often the worker tries
        f.due(payment);
        f.worker.tick();
        assertThat(f.status(payment)).isEqualTo("UNKNOWN");

        f.stub.up();
        f.stub.byReference("by-reference-not-found");
        f.stub.create("create-succeeded");
        f.due(payment);
        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("CAPTURED");
        assertThat(f.stub.creates()).hasSize(1);
        assertThat(f.stub.creates().get(0).header("Idempotency-Key")).isEqualTo("booking:" + booking + ":charge");
    }

    @Test
    void aTimedOutCallIsResentWithTheIdenticalKeyNeverANewPayment() {
        UUID payment = f.initiated();
        UUID booking = f.bookingOf(payment);
        f.stub.create("create-succeeded");
        f.stub.delay(1200);                                     // past the 400 ms read timeout: the answer is lost

        f.worker.tick();
        assertThat(f.status(payment)).isEqualTo("UNKNOWN");
        assertThat(f.stub.creates()).hasSize(1);                // the request did reach the provider

        f.stub.delay(0);
        f.stub.byReference("by-reference-not-found");           // the provider has nothing recorded: resend
        f.due(payment);
        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("CAPTURED");
        assertThat(f.stub.creates()).hasSize(2);
        assertThat(f.stub.creates().get(0).header("Idempotency-Key"))
                .isEqualTo(f.stub.creates().get(1).header("Idempotency-Key"))
                .isEqualTo("booking:" + booking + ":charge");
        assertThat(f.stub.creates().get(0).body()).isEqualTo(f.stub.creates().get(1).body());
    }

    @Test
    void backAfterPayByResolvesAndFailsWithTheTombstone() throws IOException {
        UUID payment = f.initiated();
        f.stub.down();
        f.worker.tick();
        assertThat(f.status(payment)).isEqualTo("UNKNOWN");

        f.stub.up();
        f.stub.byReference("by-reference-not-found");
        f.stub.resolve("resolve-tombstoned");
        f.payByPassed(payment);
        f.due(payment);
        f.worker.tick();

        assertThat(f.status(payment)).isEqualTo("FAILED");
        assertThat(f.failureCode(payment)).isEqualTo("REFERENCE_TOMBSTONED");
        assertThat(f.stub.creates()).isEmpty();                 // no charge after pay_by, ever
        assertThat(f.stub.calls("POST", "/v1/payments/by-reference/").get(0).header("Idempotency-Key"))
                .startsWith("resolve:");
        assertThat(f.events("PaymentFailed", payment)).isEqualTo(1);
    }

    @Test
    void theBreakerOpensUnderAnOutageAndEveryPaymentStaysUnknown() {
        UUID[] payments = new UUID[12];
        for (int i = 0; i < payments.length; i++) {
            payments[i] = f.initiated();
        }
        f.stub.down();

        f.worker.tick();                                        // a batch is 10 payments
        f.worker.tick();

        CircuitBreaker breaker = f.app.getBean(CircuitBreakerRegistry.class).circuitBreaker("provider");
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        for (UUID payment : payments) {
            assertThat(f.status(payment)).isEqualTo("UNKNOWN");
            assertThat(f.failureCode(payment)).isNull();
        }
    }
}
