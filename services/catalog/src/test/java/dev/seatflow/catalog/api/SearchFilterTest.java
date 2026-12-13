package dev.seatflow.catalog.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.seatflow.platform.admin.ApiException;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class SearchFilterTest {

    private static SearchFilter filter(String q, String city, LocalDate date, Long min, Long max, int page, int size) {
        return new SearchFilter(q, city, date, null, null, min, max, null, page, size);
    }

    @Test
    void everyWordBecomesAPrefixAndOperatorsNeverReachTheQuery() {
        assertThat(filter("salt orb", null, null, null, null, 0, 20).tsQuery()).isEqualTo("salt:* & orb:*");
        assertThat(filter("  Grandmother's!", null, null, null, null, 0, 20).tsQuery())
                .isEqualTo("Grandmother:* & s:*");
        assertThat(filter("a|b & !c:(d)", null, null, null, null, 0, 20).tsQuery())
                .isEqualTo("a:* & b:* & c:* & d:*");
        assertThat(filter("');--", null, null, null, null, 0, 20).tsQuery()).isEmpty();
    }

    @Test
    void outOfRangeInputIsRefused() {
        assertThat(filter("x".repeat(100), "Delhi", LocalDate.of(2026, 12, 13), 1L, 1L, 1000, 50).size())
                .isEqualTo(50);
        for (Runnable bad : new Runnable[] {
            () -> filter(null, null, null, null, null, -1, 20),
            () -> filter(null, null, null, null, null, 1001, 20),
            () -> filter(null, null, null, null, null, 0, 0),
            () -> filter(null, null, null, null, null, 0, 51),
            () -> filter("x".repeat(101), null, null, null, null, 0, 20),
            () -> filter(null, "x".repeat(101), null, null, null, 0, 20),
            () -> filter(null, "a\0b", null, null, null, 0, 20),
            () -> filter(null, null, LocalDate.of(10000, 1, 1), null, null, 0, 20),
            () -> filter(null, null, null, 2L, 1L, 0, 20)
        }) {
            assertThatThrownBy(bad::run).isInstanceOf(ApiException.class).hasMessage("INVALID_REQUEST");
        }
    }
}
