package dev.seatflow.catalog.movie;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class TmdbClientTest {

    private static final String TOKEN = "it.read.token";

    @Test
    void aBlankTokenMeansNotConfigured() {
        assertThat(new TmdbClient("http://127.0.0.1:1", "").configured()).isFalse();
        assertThat(new TmdbClient("http://127.0.0.1:1", "  \n").configured()).isFalse();
        assertThat(new TmdbClient("http://127.0.0.1:1", TOKEN).configured()).isTrue();
    }

    @Test
    void readsNowPlayingWithDetailsAndSendsTheTokenOnlyInTheHeader() throws Exception {
        try (var tmdb = TmdbStub.with(200, TmdbStub.ONE_FILM)) {
            List<NewMovie> found = new TmdbClient(tmdb.url(), TOKEN + "\n").nowPlaying();

            assertThat(found).containsExactly(new NewMovie("7", "Stub Film", "o", "hi", List.of("Drama"), 121,
                    LocalDate.of(2026, 11, 1), "/p.jpg"));
            assertThat(tmdb.seen).containsExactly(
                    "Bearer it.read.token /3/movie/now_playing?language=en-US&region=IN&page=1",
                    "Bearer it.read.token /3/movie/7?language=en-US");
        }
    }

    @Test
    void skipsUnusableEntriesAndDropsUnusableFields() throws Exception {
        String list = "{\"results\":["
                + "{\"id\":1,\"title\":\"Adult\",\"adult\":true},"
                + "{\"id\":2,\"title\":\" \"},"
                + "{\"id\":3,\"title\":null},"
                + "{\"title\":\"No id\"},"
                + "{\"id\":4,\"title\":\"Bare\",\"overview\":null,\"original_language\":null,"
                + "\"poster_path\":\"https://evil.example/x.jpg\",\"release_date\":\"2026-02-30\"}]}";
        try (var tmdb = new TmdbStub(path -> new TmdbStub.Reply(200,
                path.endsWith("now_playing") ? list : "{\"runtime\":0,\"genres\":[]}"))) {
            assertThat(new TmdbClient(tmdb.url(), TOKEN).nowPlaying())
                    .containsExactly(new NewMovie("4", "Bare", "", "en", List.of(), null, null, null));
        }
    }

    @Test
    void takesAtMostTwentyMovies() throws Exception {
        String list = IntStream.rangeClosed(1, 25)
                .mapToObj(i -> "{\"id\":" + i + ",\"title\":\"M" + i + "\"}")
                .collect(Collectors.joining(",", "{\"results\":[", "]}"));
        try (var tmdb = TmdbStub.with(200, list)) {
            assertThat(new TmdbClient(tmdb.url(), TOKEN).nowPlaying()).hasSize(20);
            assertThat(tmdb.seen).hasSize(21);
        }
    }

    @Test
    void anErrorStatusARedirectOrAHugeAnswerFailsWithoutNamingTheRequest() throws Exception {
        try (var tmdb = TmdbStub.with(401, "{}")) {
            assertThatThrownBy(() -> new TmdbClient(tmdb.url(), TOKEN).nowPlaying())
                    .isInstanceOf(IOException.class).hasMessage("TMDB answered 401");
        }
        try (var tmdb = TmdbStub.with(302, "")) { // never follow: the token would travel along
            assertThatThrownBy(() -> new TmdbClient(tmdb.url(), TOKEN).nowPlaying())
                    .hasMessage("TMDB answered 302");
            assertThat(tmdb.seen).hasSize(1);
        }
        try (var tmdb = TmdbStub.with(200, "{\"x\":\"" + "a".repeat(1024 * 1024) + "\"}")) {
            assertThatThrownBy(() -> new TmdbClient(tmdb.url(), TOKEN).nowPlaying())
                    .hasMessage("TMDB answer too large");
        }
        assertThatThrownBy(() -> new TmdbClient("http://127.0.0.1:1", TOKEN).nowPlaying())
                .isInstanceOf(IOException.class).hasMessage("TMDB request failed").hasNoCause();
    }
}
