package dev.seatflow.chaos;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Background customers: each journey holds one seat, creates a booking, pays with a good test card and waits for the
 * booking to end. A journey is as patient as a browser that retries with the same idempotency keys: a service that
 * is down (connection refused, 5xx) is retried until the journey's deadline, so a journey that ends badly after a
 * crash is a finding, not an artefact of impatience. The two dev customers are the only users, and Seat allows one
 * active hold per user per show, so a (user, show) pair is a lane and only one journey uses a lane at a time.
 */
final class Traffic {

    static final Set<String> TERMINAL = Set.of("CONFIRMED", "FAILED_SEATS_UNAVAILABLE", "FAILED_PAYMENT", "REFUNDED",
            "EXPIRED", "CANCELLED");

    /** @param outcome the booking's final status, or HOLD_&lt;http status&gt; / CREATE_&lt;status&gt; / TIMEOUT:&lt;last status&gt; */
    record Result(int id, String user, String show, String seat, String bookingId, String outcome) {
    }

    private final Chaos chaos;
    private final String tag;
    private final int shows;
    private final int journeys;
    private final Duration patience;
    private final boolean retryRefusedHolds;
    private final ExecutorService pool;
    private final Map<String, Semaphore> lanes = new ConcurrentHashMap<>();
    private final AtomicInteger[] nextSeat;
    private final Map<Integer, Result> results = new ConcurrentHashMap<>();
    private final AtomicInteger finished = new AtomicInteger();
    private volatile boolean started;

    /**
     * @param retryRefusedHolds false: a refused hold (503 while Redis is down, 409) ends the journey, because that
     *                          refusal is what the scenario observes; true: connection errors and 5xx are retried
     */
    Traffic(Chaos chaos, String tag, int shows, int journeys, int parallel, Duration patience, boolean retryRefusedHolds) {
        this.chaos = chaos;
        this.tag = tag;
        this.shows = shows;
        this.journeys = journeys;
        this.patience = patience;
        this.retryRefusedHolds = retryRefusedHolds;
        this.pool = Executors.newFixedThreadPool(parallel);
        this.nextSeat = new AtomicInteger[shows];
        for (int i = 0; i < shows; i++) {
            nextSeat[i] = new AtomicInteger();
        }
        if (journeys > shows * 100) {
            throw new IllegalArgumentException("more journeys than seats");
        }
    }

    Traffic start() {
        started = true;
        for (int i = 0; i < journeys; i++) {
            int id = i;
            pool.submit(() -> {
                try {
                    results.put(id, journey(id));
                } catch (Throwable t) {
                    results.put(id, new Result(id, "?", "?", "?", null, "TEST_ERROR:" + t));
                } finally {
                    finished.incrementAndGet();
                }
            });
        }
        return this;
    }

    int finished() {
        return finished.get();
    }

    /** Waits for every journey to end; fails if the deadline passes first. */
    List<Result> await(Duration max) {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(max.toSeconds(), TimeUnit.SECONDS)) {
                pool.shutdownNow();
                throw new AssertionError("journeys still running after " + max + ": " + finished.get() + "/" + journeys
                        + " finished, unfinished: " + unfinished());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return new ArrayList<>(results.values());
    }

    private String unfinished() {
        List<Integer> ids = new ArrayList<>();
        for (int i = 0; i < journeys; i++) {
            if (!results.containsKey(i)) {
                ids.add(i);
            }
        }
        return ids.toString();
    }

    private Result journey(int id) {
        String user = id % 2 == 0 ? "customer1" : "customer2";
        int showIndex = (id / 2) % shows;
        String show = Chaos.show(tag, showIndex + 1);
        String seat = Chaos.seat(nextSeat[showIndex].getAndIncrement());
        Semaphore lane = lanes.computeIfAbsent(user + "/" + show, k -> new Semaphore(1, true));
        Instant deadline = Instant.now().plus(patience);
        try {
            lane.acquireUninterruptibly();
            return run(id, user, show, seat, deadline);
        } finally {
            lane.release();
        }
    }

    private Result run(int id, String user, String show, String seat, Instant deadline) {
        List<String> seats = List.of(seat);
        // 1. the hold; a constant key per journey makes a retry after a lost reply replay the same hold
        Chaos.Response held = null;
        String holdKey = "hold-" + tag + "-" + id + "-" + System.nanoTime();
        while (true) {
            try {
                held = chaos.http("POST", chaos.seatUrl() + "/v1/shows/" + show + "/holds", chaos.customerToken(user),
                        Map.of("seatIds", seats, "showVersion", 1), Map.of("Idempotency-Key", holdKey));
            } catch (UncheckedIOException | IllegalStateException | AssertionError down) {
                held = null;
            }
            boolean retry = held == null ? retryRefusedHolds : held.status() == 429 || (retryRefusedHolds && held.status() >= 500);
            if (!retry || Instant.now().isAfter(deadline)) {
                break;
            }
            Chaos.pause(Duration.ofMillis(500));
        }
        if (held == null) {
            return new Result(id, user, show, seat, null, "HOLD_NO_ANSWER");
        }
        if (held.status() != 201) {
            return new Result(id, user, show, seat, null, "HOLD_" + held.status());
        }
        Chaos.Hold hold = Chaos.asHold(show, seats, held);

        // 2. create the booking, same key on every retry
        String bookingId = null;
        String last = "no answer";
        while (bookingId == null) {
            try {
                Chaos.Response created = chaos.createBooking(chaos.customerToken(user), hold);
                last = String.valueOf(created.status());
                if (created.status() == 200 || created.status() == 201) {
                    bookingId = created.text("bookingId");
                } else if (created.status() != 429 && created.status() < 500) {
                    return new Result(id, user, show, seat, null, "CREATE_" + created.status());
                }
            } catch (UncheckedIOException | IllegalStateException | AssertionError down) {
                last = "no answer";
            }
            if (bookingId == null) {
                if (Instant.now().isAfter(deadline)) {
                    return new Result(id, user, show, seat, null, "CREATE_TIMEOUT:" + last);
                }
                Chaos.pause(Duration.ofMillis(500));
            }
        }

        // 3. wait for the reservation, 4. pay (same token and key on every retry)
        String status = pollUntil(user, bookingId, deadline, "AWAITING_PAYMENT");
        if ("AWAITING_PAYMENT".equals(status)) {
            String card = null;
            boolean accepted = false;
            while (!accepted) {
                try {
                    if (card == null) {
                        card = chaos.tokenize(Chaos.CARD_OK);
                    }
                    Chaos.Response paid = chaos.payResponse(chaos.customerToken(user), bookingId, card);
                    if (paid.status() == 202) {
                        accepted = true;
                    } else if (paid.status() == 409 || paid.status() == 404) {
                        break; // closed or expired already: the booking's own status says why
                    }
                } catch (UncheckedIOException | IllegalStateException | AssertionError down) {
                    // Booking or the simulator is not answering: try again
                }
                if (!accepted) {
                    if (Instant.now().isAfter(deadline)) {
                        break;
                    }
                    Chaos.pause(Duration.ofMillis(500));
                }
            }
        }

        // 5. the end
        status = pollUntil(user, bookingId, deadline, null);
        return new Result(id, user, show, seat, bookingId, TERMINAL.contains(status) ? status : "TIMEOUT:" + status);
    }

    /** Polls the booking until it is {@code want} (or any terminal status, or the deadline); returns the last status seen. */
    private String pollUntil(String user, String bookingId, Instant deadline, String want) {
        String status = "UNKNOWN";
        while (true) {
            try {
                Chaos.Response r = chaos.booking(chaos.customerToken(user), bookingId);
                if (r.status() == 200) {
                    JsonNode s = r.body().path("status");
                    status = s.asText();
                    if (status.equals(want) || TERMINAL.contains(status)) {
                        return status;
                    }
                }
            } catch (UncheckedIOException | IllegalStateException | AssertionError down) {
                // Booking is down or restarting
            }
            if (Instant.now().isAfter(deadline)) {
                return status;
            }
            Chaos.pause(Duration.ofMillis(400));
        }
    }

    static long count(List<Result> results, String outcome) {
        return results.stream().filter(r -> r.outcome().equals(outcome)).count();
    }

    static String summary(List<Result> results) {
        Map<String, Long> by = new java.util.TreeMap<>();
        results.forEach(r -> by.merge(r.outcome().replaceAll(":.*", ""), 1L, Long::sum));
        return by.toString();
    }
}
