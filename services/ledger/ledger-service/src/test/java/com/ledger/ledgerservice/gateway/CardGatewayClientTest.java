package com.ledger.ledgerservice.gateway;

import com.ledger.ledgerservice.testsupport.StubCardGateway;
import com.ledger.ledgerservice.testsupport.StubCardGateway.Scenario;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** How the card gateway's answers are read. Only a definitive answer is Ok or Refused. */
class CardGatewayClientTest {

    private static final StubCardGateway GATEWAY = new StubCardGateway();

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final CardGatewayClient client = client(GATEWAY.url(), StubCardGateway.SERVICE_KEY);
    private final String object = UUID.randomUUID().toString();

    private CardGatewayClient client(String url, String key) {
        return new CardGatewayClient(url, key, Duration.ofMillis(500), Duration.ofMillis(1000), meters);
    }

    @BeforeEach
    @AfterEach
    void reset() {
        GATEWAY.reset();
    }

    private String key(String operation, int attempt) {
        return object + ":" + operation + ":" + attempt;
    }

    private GatewayResult authorize(int attempt) {
        return client.authorize(key("authorize", attempt), "tok_0123456789abcdef", 45000, "INR",
                Instant.now().plus(1, ChronoUnit.HOURS));
    }

    private double alerts() {
        Counter counter = meters.find("seatflow_alert_total").tag("code", "GATEWAY_REQUEST_REJECTED").counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void theFourOperations() {
        GatewayResult.Ok authorized = (GatewayResult.Ok) authorize(1);
        assertThat(authorized.status()).isEqualTo("AUTHORIZED");
        UUID charge = authorized.chargeId();
        assertThat(client.capture(key("capture", 1), charge)).isEqualTo(new GatewayResult.Ok(charge, "CAPTURED"));
        assertThat(client.refund(key("refund", 1), charge, 100)).isEqualTo(new GatewayResult.Ok(charge, "REFUNDED"));
        assertThat(client.voidCharge(key("void", 1), charge)).isEqualTo(new GatewayResult.Refused("NOT_VOIDABLE"));
        assertThat(client.refund(key("refund", 2), charge, 100))
                .as("one success per operation").isEqualTo(new GatewayResult.Ok(charge, "REFUNDED"));
        assertThat(GATEWAY.performed()).hasSize(3);
        assertThat(alerts()).isZero();
    }

    @Test
    void aDeclinedAuthorizeIsA200AndStillARefusal() {
        GATEWAY.scenario("authorize", Scenario.DECLINE);
        assertThat(authorize(1)).isEqualTo(new GatewayResult.Refused("DECLINED"));
        assertThat(client.operation(key("authorize", 1))).isEqualTo(new GatewayResult.Refused("DECLINED"));
        assertThat(client.resolve(key("authorize", 1))).isEqualTo(new GatewayResult.Refused("DECLINED"));
    }

    @Test
    void aDeclinedCaptureIsARefusal() {
        UUID charge = ((GatewayResult.Ok) authorize(1)).chargeId();
        GATEWAY.scenario("capture", Scenario.INSUFFICIENT_FUNDS);
        assertThat(client.capture(key("capture", 1), charge))
                .isEqualTo(new GatewayResult.Refused("INSUFFICIENT_FUNDS"));
    }

    @Test
    void everyFaultIsUnknownAndNoAlert() {
        for (Scenario scenario : List.of(Scenario.TIMEOUT_APPLIED, Scenario.TIMEOUT_NOT_APPLIED,
                Scenario.ERROR_500_APPLIED, Scenario.ERROR_500_NOT_APPLIED)) {
            GATEWAY.reset();
            GATEWAY.scenario("authorize", scenario);
            long start = System.nanoTime();
            assertThat(authorize(1)).as(scenario.name()).isInstanceOf(GatewayResult.Unknown.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).as(scenario.name())
                    .isLessThan(Duration.ofMillis(StubCardGateway.STALL_MILLIS));
        }
        GATEWAY.down(true);
        assertThat(authorize(1)).isInstanceOf(GatewayResult.Unknown.class);
        assertThat(client("http://127.0.0.1:1", "k").resolve(key("capture", 1)))
                .isInstanceOf(GatewayResult.Unknown.class);
        assertThat(alerts()).isZero();
    }

    @Test
    void callerErrorsAreUnknownWithAnAlert() {
        record Case(int status, String code) {
        }
        List<Case> cases = List.of(new Case(409, "IDEMPOTENCY_CONFLICT"), new Case(422, "KEY_MISMATCH"),
                new Case(422, "INVALID_REQUEST"), new Case(404, "NOT_FOUND"), new Case(409, "SOMETHING_NEW"),
                new Case(401, "UNAUTHORIZED"), new Case(400, "INVALID_IDEMPOTENCY_KEY"), new Case(200, "ODD"));
        int expected = 0;
        for (Case c : cases) {
            GATEWAY.answer("capture", c.status(), Map.of("code", c.code()));
            assertThat(client.capture(key("capture", 1), UUID.randomUUID())).as(c.code())
                    .isInstanceOf(GatewayResult.Unknown.class);
            assertThat(alerts()).as(c.code()).isEqualTo(++expected);
        }
        assertThat(client(GATEWAY.url(), "wrong").resolve(key("capture", 1)))
                .isInstanceOf(GatewayResult.Unknown.class);
        assertThat(alerts()).isEqualTo(expected + 1);
    }

    @Test
    void theClosedListOfRefusals() {
        for (String code : List.of("DECLINED", "INSUFFICIENT_FUNDS", "CAPTURE_DEADLINE_PASSED", "NOT_AUTHORIZED",
                "NOT_VOIDABLE", "NOT_CAPTURED", "REFUND_EXCEEDS_CHARGE", "KEY_TOMBSTONED")) {
            GATEWAY.answer("capture", 409, Map.of("code", code));
            assertThat(client.capture(key("capture", 1), UUID.randomUUID())).isEqualTo(new GatewayResult.Refused(code));
        }
        GATEWAY.answer("authorize", 422, Map.of("code", "INVALID_TOKEN"));
        assertThat(authorize(1)).isEqualTo(new GatewayResult.Refused("INVALID_TOKEN"));
        assertThat(alerts()).isZero();
    }

    @Test
    void aMissingOperationIsUnknownNotRefused() {
        assertThat(client.operation(key("capture", 1))).isInstanceOf(GatewayResult.Unknown.class);
        assertThat(alerts()).isZero();
    }

    @Test
    void resolveTombstonesOrReportsTheSuccess() {
        assertThat(client.resolve(key("capture", 1))).isEqualTo(new GatewayResult.Refused("TOMBSTONED"));
        assertThat(client.operation(key("capture", 2))).isEqualTo(new GatewayResult.Refused("TOMBSTONED"));
        GatewayResult.Ok authorized = (GatewayResult.Ok) authorize(1);
        assertThat(client.capture(key("capture", 1), authorized.chargeId()))
                .isEqualTo(new GatewayResult.Refused("KEY_TOMBSTONED"));
        assertThat(client.resolve(key("authorize", 1))).isEqualTo(authorized);
    }

    /** The HTTP client would quote a bad header value in its exception, and so into a log. */
    @Test
    void anUnusableServiceKeyStopsTheStartWithoutShowingIt() {
        for (String bad : List.of("", "  ", "abc\ndef", "abc def")) {
            assertThatThrownBy(() -> client(GATEWAY.url(), bad)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("LEDGER_GATEWAY_SERVICE_KEY").hasMessageNotContaining("abc");
        }
    }

    @Test
    void noCallIsMadeInsideATransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> authorize(1)).isInstanceOf(IllegalStateException.class);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertThat(GATEWAY.requests()).isEmpty();
    }
}
