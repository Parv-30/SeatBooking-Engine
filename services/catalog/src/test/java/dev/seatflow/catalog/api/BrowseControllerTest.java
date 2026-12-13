package dev.seatflow.catalog.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.seatflow.platform.web.ApiExceptionHandler;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Request handling only; the SQL is BrowseIT's job. */
class BrowseControllerTest {

    private final BrowseQueries queries = mock(BrowseQueries.class);
    private final MockMvc http = MockMvcBuilders.standaloneSetup(new BrowseController(queries))
            .setControllerAdvice(new ApiExceptionHandler())
            .build();

    @Test
    void passesEveryFilterOn() throws Exception {
        UUID movie = UUID.randomUUID();
        http.perform(get("/v1/shows?q=salt&city=Delhi&date=2026-12-15&genre=Drama&language=en"
                        + "&minPricePaise=100&maxPricePaise=200&movieId=" + movie + "&page=2&size=5"))
                .andExpect(status().isOk());

        var filter = ArgumentCaptor.forClass(SearchFilter.class);
        verify(queries).shows(filter.capture());
        assertThat(filter.getValue()).isEqualTo(new SearchFilter("salt", "Delhi", LocalDate.of(2026, 12, 15),
                "Drama", "en", 100L, 200L, movie, 2, 5));
    }

    @Test
    void defaultsToTheFirstPageOfTwenty() throws Exception {
        http.perform(get("/v1/movies")).andExpect(status().isOk());

        verify(queries).movies(new SearchFilter(null, null, null, null, null, null, null, null, 0, 20));
    }

    @Test
    void badParametersAre400() throws Exception {
        for (String query : List.of("size=51", "page=x", "date=15-12-2026", "movieId=abc",
                "minPricePaise=2&maxPricePaise=1")) {
            http.perform(get("/v1/shows?" + query)).andExpect(status().isBadRequest());
        }
    }

    @Test
    void anUnknownOrMalformedIdIs404() throws Exception {
        when(queries.show(any())).thenReturn(Optional.empty());
        when(queries.movie(any())).thenReturn(Optional.empty());
        for (String id : List.of("abc", UUID.randomUUID().toString())) {
            http.perform(get("/v1/shows/" + id))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SHOW_NOT_FOUND"));
            http.perform(get("/v1/movies/" + id))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("MOVIE_NOT_FOUND"));
        }
    }

    @Test
    void theAttributionAppearsOnlyWithTmdbRowsAndTheExtraRowOnlySaysThereIsMore() {
        var rows = List.of(new BrowseQueries.Sourced<>("a", "SAMPLE"), new BrowseQueries.Sourced<>("b", "SAMPLE"),
                new BrowseQueries.Sourced<>("c", "TMDB"));
        var first = BrowseQueries.page(rows, 0, 2);
        assertThat(first.items()).containsExactly("a", "b");
        assertThat(first.hasMore()).isTrue();
        assertThat(first.attribution()).isNull();

        var all = BrowseQueries.page(rows, 0, 3);
        assertThat(all.hasMore()).isFalse();
        assertThat(all.attribution())
                .isEqualTo("This product uses the TMDB API but is not endorsed or certified by TMDB.");
    }
}
