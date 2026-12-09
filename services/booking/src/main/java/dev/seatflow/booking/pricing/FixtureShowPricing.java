package dev.seatflow.booking.pricing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.platform.admin.ApiException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * A pricing file behind {@link ShowPricingPort} until Catalog exists. The file is read and validated once at start
 * ({@code classpath:pricing-fixture.json}, or the path in {@code BOOKING_PRICING_FIXTURE}); a bad file stops the start
 * instead of pricing wrongly later. An entry may give {@code startsInHours} instead of {@code startsAtUtc}: it is
 * turned into a fixed instant at load.
 */
@Component
public class FixtureShowPricing implements ShowPricingPort {

    static final long MAX_TIER_PAISE = 100_000_000L;
    private static final int MAX_SHOWS = 10_000;
    private static final int MAX_SEATS_PER_SHOW = 50_000;
    private static final int MAX_TIERS = 64;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern SEAT = Pattern.compile("[A-Za-z0-9_.:-]{1,32}");
    private static final List<String> ROOT_KEYS = List.of("_comment", "shows");
    private static final List<String> SHOW_KEYS = List.of("showVersion", "status", "startsAtUtc", "startsInHours",
            "venueTz", "currency", "tiers", "seatTiers");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, ShowPricing> shows;

    @Autowired
    public FixtureShowPricing(@Value("${booking.pricing.fixture:}") String path, Clock clock) {
        this.shows = load(path, clock.instant());
    }

    /** For tests of the file format. */
    public static FixtureShowPricing fromJson(String json, Clock clock) {
        return new FixtureShowPricing(parse(readTree(json), clock.instant()));
    }

    private FixtureShowPricing(Map<String, ShowPricing> shows) {
        this.shows = shows;
    }

    @Override
    public ShowPricing get(String showId) {
        ShowPricing found = showId == null ? null : shows.get(showId);
        if (found == null) {
            throw new ApiException(404, "SHOW_NOT_FOUND");
        }
        return found;
    }

    private static Map<String, ShowPricing> load(String path, Instant now) {
        try (InputStream in = path == null || path.isBlank()
                ? FixtureShowPricing.class.getResourceAsStream("/pricing-fixture.json")
                : Files.newInputStream(Path.of(path))) {
            if (in == null) {
                throw new IllegalStateException("pricing fixture not found");
            }
            return parse(JSON.readTree(in), now);
        } catch (IOException e) {
            throw new IllegalStateException("pricing fixture cannot be read: " + e.getClass().getSimpleName());
        }
    }

    private static JsonNode readTree(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            throw new IllegalStateException("pricing fixture is not JSON");
        }
    }

    private static Map<String, ShowPricing> parse(JsonNode root, Instant now) {
        if (root == null || !root.isObject() || !ROOT_KEYS.containsAll(names(root)) || !root.path("shows").isObject()
                || root.path("shows").size() > MAX_SHOWS) {
            throw new IllegalStateException("pricing fixture: expected an object with \"shows\"");
        }
        Map<String, ShowPricing> out = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : root.path("shows").properties()) {
            String id = entry.getKey();
            if (!ID.matcher(id).matches()) {
                throw bad(id, "show id");
            }
            out.put(id, show(id, entry.getValue(), now));
        }
        return Map.copyOf(out);
    }

    private static ShowPricing show(String id, JsonNode node, Instant now) {
        if (!node.isObject() || !SHOW_KEYS.containsAll(names(node))) {
            throw bad(id, "unknown or missing fields");
        }
        if (!node.path("showVersion").isIntegralNumber() || !node.path("showVersion").canConvertToLong()
                || node.path("showVersion").asLong() < 0) {
            throw bad(id, "showVersion");
        }
        String status = text(node, "status", id, 32);
        Instant startsAt = startsAt(id, node, now);
        String tz = text(node, "venueTz", id, 64);
        try {
            ZoneId.of(tz);
        } catch (DateTimeException e) {
            throw bad(id, "venueTz");
        }
        if (!"INR".equals(text(node, "currency", id, 3))) {
            throw bad(id, "currency (only INR)");
        }
        Map<String, Long> tiers = new HashMap<>();
        JsonNode tierNode = node.path("tiers");
        if (!tierNode.isObject() || tierNode.isEmpty() || tierNode.size() > MAX_TIERS) {
            throw bad(id, "tiers");
        }
        for (Map.Entry<String, JsonNode> tier : tierNode.properties()) {
            JsonNode price = tier.getValue();
            if (!ID.matcher(tier.getKey()).matches() || !price.isIntegralNumber() || !price.canConvertToLong()
                    || price.asLong() < 1 || price.asLong() > MAX_TIER_PAISE) {
                throw bad(id, "tier price (integer paise, 1.." + MAX_TIER_PAISE + ")");
            }
            tiers.put(tier.getKey(), price.asLong());
        }
        Map<String, String> seats = new HashMap<>();
        JsonNode seatNode = node.path("seatTiers");
        if (!seatNode.isObject() || seatNode.isEmpty() || seatNode.size() > MAX_SEATS_PER_SHOW) {
            throw bad(id, "seatTiers");
        }
        for (Map.Entry<String, JsonNode> seat : seatNode.properties()) {
            if (!SEAT.matcher(seat.getKey()).matches() || !seat.getValue().isTextual()
                    || !tiers.containsKey(seat.getValue().asText())) {
                throw bad(id, "seatTiers entry (seat id, and a tier that exists)");
            }
            seats.put(seat.getKey(), seat.getValue().asText());
        }
        return new ShowPricing(node.path("showVersion").asLong(), status, startsAt, tz, "INR", tiers, seats);
    }

    private static Instant startsAt(String id, JsonNode node, Instant now) {
        boolean absolute = node.has("startsAtUtc");
        boolean relative = node.has("startsInHours");
        if (absolute == relative) {
            throw bad(id, "exactly one of startsAtUtc and startsInHours");
        }
        if (absolute) {
            try {
                return Instant.parse(text(node, "startsAtUtc", id, 40));
            } catch (DateTimeException e) {
                throw bad(id, "startsAtUtc");
            }
        }
        JsonNode hours = node.path("startsInHours");
        if (!hours.isIntegralNumber() || !hours.canConvertToLong() || Math.abs(hours.asLong()) > 24 * 365 * 5) {
            throw bad(id, "startsInHours");
        }
        return now.plus(Duration.ofHours(hours.asLong()));
    }

    private static String text(JsonNode node, String field, String id, int max) {
        JsonNode value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank() || value.asText().length() > max) {
            throw bad(id, field);
        }
        return value.asText();
    }

    private static List<String> names(JsonNode node) {
        List<String> out = new java.util.ArrayList<>();
        for (Iterator<String> it = node.fieldNames(); it.hasNext();) {
            out.add(it.next());
        }
        return out;
    }

    private static IllegalStateException bad(String id, String what) {
        return new IllegalStateException("pricing fixture: show " + id + ": invalid " + what);
    }
}
