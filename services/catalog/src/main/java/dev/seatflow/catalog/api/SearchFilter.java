package dev.seatflow.catalog.api;

import dev.seatflow.platform.admin.ApiException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Collectors;

/** The optional query parameters of the browse routes, validated: anyone may send them. */
public record SearchFilter(String q, String city, LocalDate date, String genre, String language,
        Long minPricePaise, Long maxPricePaise, UUID movieId, int page, int size) {

    public SearchFilter {
        if (page < 0 || page > 1000 || size < 1 || size > 50 || bad(q) || bad(city) || bad(genre) || bad(language)
                || (date != null && (date.getYear() < 1 || date.getYear() > 9999))
                || (minPricePaise != null && maxPricePaise != null && minPricePaise > maxPricePaise)) {
            throw new ApiException(400, "INVALID_REQUEST");
        }
    }

    /** Postgres refuses a NUL in a text value. */
    private static boolean bad(String s) {
        return s != null && (s.length() > 100 || s.indexOf('\0') >= 0);
    }

    /** Every word as a prefix, joined by AND; only letters, marks and digits reach to_tsquery. */
    String tsQuery() {
        return Arrays.stream(q.split("[^\\p{L}\\p{M}\\p{N}]+"))
                .filter(w -> !w.isEmpty())
                .map(w -> w + ":*")
                .collect(Collectors.joining(" & "));
    }
}
