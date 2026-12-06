package com.ledger.gatewaysimulator.messaging;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Dedup gate for RabbitMQ's at-least-once delivery, backed by processed_events' primary key.
 *
 * <p>H9: this MUST run inside the caller's transaction (propagation MANDATORY) together with the
 * effect it guards, so the dedup row and the effect commit or roll back together. It uses
 * {@code ON CONFLICT DO NOTHING} rather than catching a duplicate-key exception, because in
 * PostgreSQL a failed statement aborts the surrounding transaction.
 */
@Component
public class ProcessedEventGate {

    private final JdbcTemplate jdbcTemplate;
    private final MeterRegistry meterRegistry;

    public ProcessedEventGate(JdbcTemplate jdbcTemplate, MeterRegistry meterRegistry) {
        this.jdbcTemplate = jdbcTemplate;
        this.meterRegistry = meterRegistry;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markProcessedIfNew(UUID eventId) {
        int inserted = jdbcTemplate.update(
                "INSERT INTO processed_events (event_id) VALUES (?) ON CONFLICT (event_id) DO NOTHING", eventId);
        if (inserted == 0) {
            meterRegistry.counter("gateway_sim.rabbitmq.redelivery").increment();
            return false;
        }
        return true;
    }
}
