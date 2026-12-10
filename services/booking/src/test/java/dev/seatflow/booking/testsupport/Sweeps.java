package dev.seatflow.booking.testsupport;

import dev.seatflow.booking.domain.Sweep;
import dev.seatflow.booking.store.SweepStore;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Helpers of the sweep tests. */
public final class Sweeps {

    private Sweeps() {
    }

    /**
     * Whether the sweep's query selects the booking when {@code column} is exactly {@code now() + offset}. Update and
     * query run in one transaction, where {@code now()} is one instant, so a boundary is exact; then all is rolled back.
     */
    public static boolean selects(CheckoutHarness h, Sweep sweep, Duration age, UUID id, String column, String offset) {
        TransactionTemplate tx = new TransactionTemplate(h.app.getBean(PlatformTransactionManager.class));
        return tx.execute(s -> {
            s.setRollbackOnly();
            h.jdbc.update("UPDATE booking SET " + column + " = now() + ?::interval WHERE booking_id = ?", offset, id);
            return h.app.getBean(SweepStore.class).claim(sweep, age, Duration.ofSeconds(30), 1000).stream()
                    .anyMatch(due -> due.bookingId().equals(id));
        });
    }

    /** Every later UPDATE of this booking row fails, as a poisoned booking would (test-only DDL). */
    public static void poison(PostgreSQLContainer postgres, UUID id) throws Exception {
        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword()); Statement st = c.createStatement()) {
            String name = "poison_" + id.toString().replace("-", "");
            st.execute("CREATE FUNCTION booking." + name + "() RETURNS trigger LANGUAGE plpgsql AS "
                    + "$$ BEGIN RAISE EXCEPTION 'poisoned'; END $$");
            st.execute("CREATE TRIGGER " + name + " BEFORE UPDATE ON booking.booking FOR EACH ROW "
                    + "WHEN (OLD.booking_id = '" + id + "') EXECUTE FUNCTION booking." + name + "()");
        }
    }

    /** Runs the tasks at the same moment on their own threads and rethrows the first failure. */
    public static void together(List<Callable<Object>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CyclicBarrier start = new CyclicBarrier(tasks.size());
            List<Future<Object>> running = new ArrayList<>();
            for (Callable<Object> task : tasks) {
                running.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            for (Future<Object> f : running) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
