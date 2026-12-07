package dev.seatflow.platform.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.platform.testsupport.MessagingSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

class InboxIT {

    private static final PostgreSQLContainer POSTGRES = MessagingSupport.postgres();
    private static ConfigurableApplicationContext app;
    private static InboxGuard inbox;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void start() {
        POSTGRES.start();
        MessagingSupport.createSchema(POSTGRES);
        app = MessagingSupport.start(POSTGRES, List.of(), "seatflow.outbox.relay.enabled=false");
        inbox = app.getBean(InboxGuard.class);
        jdbc = app.getBean(JdbcTemplate.class);
        jdbc.execute("CREATE TABLE effect (event_id uuid NOT NULL)");
    }

    @AfterAll
    static void stop() {
        app.close();
        POSTGRES.stop();
    }

    @BeforeEach
    void clean() {
        MessagingSupport.truncate(jdbc);
        jdbc.execute("TRUNCATE effect");
    }

    private static void effect(UUID id) {
        jdbc.update("INSERT INTO effect (event_id) VALUES (?)", id);
    }

    private static long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    @Test
    void aDuplicateRunsTheChangeOnce() {
        UUID id = UUID.randomUUID();
        assertThat(inbox.once("booking", id, () -> effect(id))).isTrue();
        assertThat(inbox.once("booking", id, () -> effect(id))).isFalse();
        assertThat(count("effect")).isEqualTo(1);
        // Another consumer of the same event has its own inbox row.
        assertThat(inbox.once("payment", id, () -> effect(id))).isTrue();
        assertThat(count("processed_event")).isEqualTo(2);
    }

    @Test
    void aFailingChangeRollsBackTheInboxRow() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> inbox.once("booking", id, () -> {
            effect(id);
            throw new IllegalStateException("boom");
        })).hasMessage("boom");
        assertThat(count("effect")).isZero();
        assertThat(count("processed_event")).isZero();
        assertThat(inbox.once("booking", id, () -> effect(id))).isTrue();
    }

    @Test
    void concurrentDuplicatesRunTheChangeOnce() throws Exception {
        UUID id = UUID.randomUUID();
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                results.add(pool.submit(() -> inbox.once("booking", id, () -> effect(id))));
            }
            int ran = 0;
            for (Future<Boolean> result : results) {
                ran += result.get() ? 1 : 0;
            }
            assertThat(ran).isEqualTo(1);
        }
        assertThat(count("effect")).isEqualTo(1);
    }
}
