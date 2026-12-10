package dev.seatflow.booking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.booking.testsupport.BookingStack;
import dev.seatflow.booking.testsupport.CheckoutHarness;
import dev.seatflow.booking.testsupport.Sweeps;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** RFC 0002 M5: 20 concurrent cancel clicks make one decision. The inline release is on, as in a deployment. */
@Testcontainers
class CancelRaceIT {

    @Container
    static final PostgreSQLContainer POSTGRES = BookingStack.postgres();

    private static CheckoutHarness h;

    @BeforeAll
    static void start() throws Exception {
        h = CheckoutHarness.start(POSTGRES, "--booking.saga.inline-budget=3s");
    }

    @AfterAll
    static void stop() throws Exception {
        h.close();
    }

    @BeforeEach
    void freeTheSeats() {
        h.voidAllTickets();
    }

    private static List<Integer> race(UUID id, String sharedKey) throws Exception {
        List<Integer> statuses = new CopyOnWriteArrayList<>();
        List<Callable<Object>> clicks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String key = sharedKey != null ? sharedKey : UUID.randomUUID().toString();
            clicks.add(() -> statuses.add(h.cancel(CheckoutHarness.USER, id, key, 45000).status()));
        }
        Sweeps.together(clicks);
        return statuses;
    }

    private static void assertOneDecision(UUID id) {
        assertThat(h.count(id, "CancellationDecided")).isEqualTo(1);
        assertThat(h.count(id, "RefundRequested")).isEqualTo(1);
        assertThat(h.count(id, "BookingCancelled")).isEqualTo(1);
        assertThat(h.status(id)).isEqualTo("CANCELLED");
        assertThat(h.seat.releaseCalls().stream().filter(c -> c.path().endsWith(id.toString()))).hasSize(1);
    }

    @Test
    void differentKeysOneWinsAndTheRestAreRefused() throws Exception {
        UUID id = h.confirmed("hold-cr-keys", "A1", "A2");

        List<Integer> statuses = race(id, null);

        assertThat(statuses).hasSize(20);
        assertThat(statuses.stream().filter(s -> s == 202)).hasSize(1);
        assertThat(statuses.stream().filter(s -> s == 409)).hasSize(19);
        assertOneDecision(id);
    }

    @Test
    void oneKeyEveryClickGetsTheSameDecision() throws Exception {
        UUID id = h.confirmed("hold-cr-same", "A1", "A2");

        assertThat(race(id, UUID.randomUUID().toString())).hasSize(20).containsOnly(202);

        assertOneDecision(id);
    }
}
