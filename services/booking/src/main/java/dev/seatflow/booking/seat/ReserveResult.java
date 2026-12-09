package dev.seatflow.booking.seat;

import java.time.Instant;
import java.util.Map;

/**
 * What Seat answered to {@code ReserveSeats}, as Booking acts on it (RFC 0002 section 6.3). {@code Retry} is transient
 * and keeps the hold (RFC 0001 amendment 1), {@code Rejected} is definitive, {@code ContractBug} is a call Seat
 * refuses as malformed or forbidden (alerted, never guessed around).
 */
public sealed interface ReserveResult {

    record Reserved(Map<String, Long> versions, Instant reservedUntil) implements ReserveResult {
    }

    record Retry(String code) implements ReserveResult {
    }

    record Rejected(String code) implements ReserveResult {
    }

    record ContractBug(String code) implements ReserveResult {
    }
}
