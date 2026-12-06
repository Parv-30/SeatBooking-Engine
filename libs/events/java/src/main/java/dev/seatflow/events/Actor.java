package dev.seatflow.events;

/** Who caused an event. Role is one of customer, admin, support, system. */
public record Actor(String id, String role) {}
