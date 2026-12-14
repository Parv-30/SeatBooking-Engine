package dev.seatflow.catalog.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.catalog.show.AdminShows;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.admin.AdminGuard;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.admin.RecentLogin;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin only (the platform's rule for {@code /admin/**}). The body is parsed inside the guard, so it is audited. */
@RestController
@RequestMapping("/admin/v1/catalog")
public class AdminShowController {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern REASON = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");

    private final AdminGuard guard;
    private final AdminShows shows;

    public AdminShowController(AdminGuard guard, AdminShows shows) {
        this.guard = guard;
        this.shows = shows;
    }

    @GetMapping("/screens")
    public List<AdminShows.ScreenOption> screens(Authentication auth) {
        return guard.run(auth, "ListScreens", "screens", null, () -> {
            List<AdminShows.ScreenOption> list = shows.screens();
            guard.viewed(auth, "ListScreens", "screens");
            return list;
        });
    }

    @GetMapping("/shows")
    public List<AdminShows.ListedShow> list(@RequestParam(name = "date", required = false) String date,
            Authentication auth) {
        return guard.run(auth, "ListShows", "shows", null, () -> {
            List<AdminShows.ListedShow> list = shows.upcoming(day(date));
            guard.viewed(auth, "ListShows", "shows");
            return list;
        });
    }

    @PostMapping("/shows/{showId}/cancel")
    public Map<String, String> cancel(@PathVariable("showId") String showId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) String body, Authentication auth) {
        String reason = reasonOf(body);
        guard.run(auth, "CancelShow", target(showId), reason, () -> {
            RecentLogin.require(auth);
            if (key == null || key.isBlank()) {
                throw new ApiException(400, "IDEMPOTENCY_KEY_REQUIRED");
            }
            if (reason == null || !REASON.matcher(reason).matches()) {
                throw new ApiException(400, "INVALID_REQUEST");
            }
            UUID id;
            try {
                id = UUID.fromString(showId);
            } catch (IllegalArgumentException e) {
                throw new ApiException(404, "SHOW_NOT_FOUND");
            }
            shows.cancel(id, reason, new Actor(auth.getName(), "admin"));
            return id;
        });
        return Map.of("showId", showId);
    }

    private static LocalDate day(String date) {
        try {
            return LocalDate.parse(date == null ? "" : date);
        } catch (DateTimeParseException e) {
            throw new ApiException(400, "INVALID_REQUEST");
        }
    }

    private static String reasonOf(String raw) {
        try {
            return JSON.readTree(raw == null ? "" : raw).path("reasonCode").textValue();
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    @PostMapping("/shows")
    public ResponseEntity<Map<String, String>> create(
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) String body, Authentication auth) {
        UUID showId = guard.run(auth, "CreateShow", target(key), null, () -> {
            RecentLogin.require(auth);
            AdminShows.NewShow show = parse(key, body);
            shows.create(show, new Actor(auth.getName(), "admin"));
            return show.showId();
        });
        return ResponseEntity.status(201).body(Map.of("showId", showId.toString()));
    }

    private static String target(String key) {
        try {
            return key == null ? "invalid-id" : UUID.fromString(key).toString();
        } catch (IllegalArgumentException e) {
            return "invalid-id";
        }
    }

    private static AdminShows.NewShow parse(String key, String raw) {
        if (key == null || key.isBlank()) {
            throw new ApiException(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        UUID showId;
        try {
            showId = UUID.fromString(key);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "INVALID_IDEMPOTENCY_KEY");
        }
        try {
            JsonNode body = JSON.readTree(raw == null ? "" : raw);
            JsonNode screen = body.path("screenId");
            JsonNode prices = body.path("prices");
            if (!screen.isTextual() || !prices.isObject() || !body.path("hot").isBoolean()) {
                throw new ApiException(400, "INVALID_REQUEST");
            }
            Map<String, Long> byTier = new LinkedHashMap<>();
            prices.fieldNames().forEachRemaining(tier -> {
                if (!prices.get(tier).isIntegralNumber() || !prices.get(tier).canConvertToLong()) {
                    throw new ApiException(400, "INVALID_PRICES");
                }
                byTier.put(tier, prices.get(tier).asLong());
            });
            return new AdminShows.NewShow(showId, UUID.fromString(body.path("movieId").asText()), screen.asText(),
                    Instant.parse(body.path("startsAt").asText()).truncatedTo(ChronoUnit.SECONDS),
                    body.path("hot").asBoolean(), byTier);
        } catch (JsonProcessingException | IllegalArgumentException | DateTimeParseException e) {
            throw new ApiException(400, "INVALID_REQUEST"); // never the parser's message: it quotes the input
        }
    }
}
