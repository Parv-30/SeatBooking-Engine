package dev.seatflow.platform.outbox;

import dev.seatflow.events.Actor;

/**
 * What a service knows about an event; the writer fills in the rest of the envelope.
 *
 * @param causationId the id of the request or event that caused this one; null means the correlation id
 * @param payload the payload as JSON text, so no Jackson node type crosses into this library
 */
public record EventDraft(String type, String aggregateId, Actor actor, String causationId, String payload) {}
