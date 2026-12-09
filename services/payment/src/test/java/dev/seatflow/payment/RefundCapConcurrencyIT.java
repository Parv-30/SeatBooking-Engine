package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.app.EventContext;
import dev.seatflow.payment.app.RefundCommand;
import dev.seatflow.payment.app.RefundCommand.Basis;
import dev.seatflow.payment.app.RefundOutcome;
import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.RefundFixture;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

class RefundCapConcurrencyIT {

    private static ConfigurableApplicationContext app;
    private static RefundFixture fx;

    @BeforeAll
    static void start() {
        app = PaymentStack.start();
        fx = new RefundFixture(app);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    private static List<RefundOutcome> race(UUID booking, BiFunction<UUID, RefundCommand, RefundOutcome> create,
                                            List<RefundCommand> commands) throws Exception {
        var pool = Executors.newFixedThreadPool(commands.size());
        try {
            var gate = new CyclicBarrier(commands.size());
            List<Future<RefundOutcome>> runs = new ArrayList<>();
            for (RefundCommand command : commands) {
                runs.add(pool.submit(() -> {
                    gate.await();
                    return create.apply(booking, command);
                }));
            }
            List<RefundOutcome> out = new ArrayList<>();
            for (var run : runs) {
                out.add(run.get());
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    private static List<RefundCommand> ten(UUID b, boolean full) {
        List<RefundCommand> all = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            all.add(full ? RefundCommand.full(b, "COMPENSATION", EventContext.NONE)
                    : new RefundCommand(b, Basis.POLICY, 40500L, 90, "CUSTOMER", EventContext.NONE));
        }
        return all;
    }

    private void check(List<RefundOutcome> outcomes, UUID b, long amount) {
        assertThat(outcomes.stream().filter(o -> o == RefundOutcome.CREATED)).hasSize(1);
        assertThat(outcomes.stream().filter(o -> o == RefundOutcome.EXISTS)).hasSize(9);
        assertThat(fx.jdbc.queryForObject("SELECT count(*) FROM refund WHERE booking_id = ?", Integer.class, b))
                .isEqualTo(1);
        assertThat(fx.reserved(b)).isEqualTo(amount);
        assertThat(fx.events(b, "RefundCreated")).isEqualTo(1);
    }

    @Test
    void tenThreadsUnderBothLocksCreateOneRefund() throws Exception {
        UUID b = fx.settled(45000);
        check(race(b, fx::create, ten(b, true)), b, 45000);
        UUID p = fx.settled(45000);
        check(race(p, fx::create, ten(p, false)), p, 40500);
    }

    @Test
    void theRowLockAloneSerialisesToo() throws Exception {
        UUID b = fx.settled(45000);
        check(race(b, fx::createRowLockOnly, ten(b, true)), b, 45000);
    }

    @Test
    void theCapIsAlsoGuardedByTheReserveStatement() {
        // A caller that read the payment, then lost the race: the conditional update refuses to pass the cap.
        UUID b = fx.settled(1000);
        fx.jdbc.update("UPDATE payment SET refund_reserved_paise = 800 WHERE booking_id = ?", b);
        var tm = app.getBean(org.springframework.transaction.PlatformTransactionManager.class);
        var payments = app.getBean(dev.seatflow.payment.store.PaymentStore.class);
        UUID paymentId = fx.jdbc.queryForObject("SELECT payment_id FROM payment WHERE booking_id = ?", UUID.class, b);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new org.springframework.transaction.support
                .TransactionTemplate(tm).executeWithoutResult(s -> payments.reserve(paymentId, 300)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(fx.reserved(b)).isEqualTo(800L);
    }
}
