package dev.seatflow.platform.work;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

class LeaseClaimsIT {

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.4");
    private static JdbcTemplate jdbc;
    private static LeaseClaims leases;

    @BeforeAll
    static void start() {
        POSTGRES.start();
        var dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE saga (id uuid PRIMARY KEY, state text NOT NULL, next_retry_at timestamptz, "
                + "lease_owner text, lease_expires_at timestamptz)");
        leases = new LeaseClaims(jdbc);
    }

    @AfterAll
    static void stop() {
        POSTGRES.stop();
    }

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE saga");
    }

    private static List<UUID> insert(int count, String state) {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            UUID id = UUID.randomUUID();
            jdbc.update("INSERT INTO saga (id, state) VALUES (?, ?)", id, state);
            ids.add(id);
        }
        return ids;
    }

    private static List<UUID> drain(String owner, CountDownLatch go) throws InterruptedException {
        go.await();
        List<UUID> mine = new ArrayList<>();
        List<UUID> batch;
        while (!(batch = leases.claim("saga", "id", "state = 'DUE'", owner, Duration.ofMinutes(1), 7)).isEmpty()) {
            mine.addAll(batch);
        }
        return mine;
    }

    @Test
    void twoWorkersClaimDisjointSets() throws Exception {
        List<UUID> all = insert(100, "DUE");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var go = new CountDownLatch(1);
            Future<List<UUID>> a = pool.submit(() -> drain("worker-a", go));
            Future<List<UUID>> b = pool.submit(() -> drain("worker-b", go));
            go.countDown();
            List<UUID> first = a.get();
            List<UUID> second = b.get();

            Set<UUID> union = new HashSet<>(first);
            union.addAll(second);
            assertThat(first).doesNotHaveDuplicates();
            assertThat(second).doesNotHaveDuplicates();
            assertThat(union).hasSize(first.size() + second.size()).containsExactlyInAnyOrderElementsOf(all);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void onlyDueRowsAreClaimedAndTheOwnerIsRecorded() {
        List<UUID> due = insert(3, "DUE");
        insert(2, "DONE");

        List<UUID> claimed = leases.claim("saga", "id", "state = 'DUE'", "w1", Duration.ofSeconds(30), 10);

        assertThat(claimed).containsExactlyInAnyOrderElementsOf(due);
        assertThat(jdbc.queryForList("SELECT DISTINCT lease_owner FROM saga WHERE state = 'DUE'", String.class))
                .containsExactly("w1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saga WHERE lease_owner IS NOT NULL", Long.class))
                .isEqualTo(3);
        // A live lease blocks a second claim.
        assertThat(leases.claim("saga", "id", "state = 'DUE'", "w2", Duration.ofSeconds(30), 10)).isEmpty();
    }

    @Test
    void anExpiredLeaseIsClaimedAgain() {
        UUID id = insert(1, "DUE").get(0);
        leases.claim("saga", "id", "state = 'DUE'", "crashed", Duration.ofMinutes(1), 1);
        jdbc.update("UPDATE saga SET lease_expires_at = now() - interval '1 second' WHERE id = ?", id);

        assertThat(leases.claim("saga", "id", "state = 'DUE'", "survivor", Duration.ofMinutes(1), 1))
                .containsExactly(id);
        assertThat(jdbc.queryForObject("SELECT lease_owner FROM saga WHERE id = ?", String.class, id))
                .isEqualTo("survivor");
    }

    @Test
    void releaseFreesTheRowOnlyForItsOwner() {
        UUID id = insert(1, "DUE").get(0);
        leases.claim("saga", "id", "state = 'DUE'", "w1", Duration.ofMinutes(1), 1);

        leases.release("saga", "id", id, "someone-else");
        assertThat(leases.claim("saga", "id", "state = 'DUE'", "w2", Duration.ofMinutes(1), 1)).isEmpty();

        leases.release("saga", "id", id, "w1");
        assertThat(leases.claim("saga", "id", "state = 'DUE'", "w2", Duration.ofMinutes(1), 1)).containsExactly(id);
    }

    @Test
    void theEarliestRetryComesFirst() {
        List<UUID> ids = insert(3, "DUE");
        jdbc.update("UPDATE saga SET next_retry_at = now() - interval '1 minute' WHERE id = ?", ids.get(0));
        jdbc.update("UPDATE saga SET next_retry_at = now() - interval '5 minutes' WHERE id = ?", ids.get(1));

        // NULL first (never tried), then the oldest retry time.
        assertThat(leases.claim("saga", "id", "state = 'DUE'", "w", Duration.ofMinutes(1), 1))
                .containsExactly(ids.get(2));
        assertThat(leases.claim("saga", "id", "state = 'DUE'", "w", Duration.ofMinutes(1), 1))
                .containsExactly(ids.get(1));
    }

    @Test
    void identifiersAreNeverInput() {
        assertThatThrownBy(() -> leases.claim("saga; DROP TABLE saga", "id", "true", "w", Duration.ofMinutes(1), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> leases.claim("saga", "id) --", "true", "w", Duration.ofMinutes(1), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> leases.release("saga x", "id", UUID.randomUUID(), "w"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
