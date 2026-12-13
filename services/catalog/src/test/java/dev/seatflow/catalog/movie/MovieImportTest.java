package dev.seatflow.catalog.movie;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** The import decisions; the SQL behind MovieStore is MovieImportIT's job. */
@ExtendWith(OutputCaptureExtension.class)
class MovieImportTest {

    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private final MovieStore store = mock(MovieStore.class);

    private MovieImport imports(String url, String token) throws IOException {
        return new MovieImport(new TmdbClient(url, token), store, CLOCK);
    }

    @Test
    void withoutATokenTheEightMadeUpMoviesAreImported() throws IOException {
        imports("http://127.0.0.1:1", "").refreshIfDue();

        var movie = ArgumentCaptor.forClass(NewMovie.class);
        verify(store, times(8)).upsert(eq("SAMPLE"), movie.capture());
        List<NewMovie> samples = movie.getAllValues();
        assertThat(samples).extracting(NewMovie::sourceId).doesNotHaveDuplicates();
        assertThat(samples).extracting(NewMovie::language).containsOnly("en", "hi", "ta")
                .contains("en", "hi", "ta");
        assertThat(samples.stream().flatMap(m -> m.genres().stream()).distinct().count()).isGreaterThanOrEqualTo(4);
        assertThat(samples).allSatisfy(m -> {
            assertThat(m.title()).isNotBlank();
            assertThat(m.overview()).isNotBlank();
            assertThat(m.genres()).isNotEmpty();
            assertThat(m.runtimeMinutes()).isBetween(95, 165);
            assertThat(m.posterPath()).isNull();
        });
    }

    @Test
    void aSuccessfulImportRetiresEverythingElseAndIsRemembered() throws IOException {
        when(store.lastSuccess("TMDB")).thenReturn(Optional.of(NOW.minus(Duration.ofHours(24))));
        try (var tmdb = TmdbStub.with(200, TmdbStub.ONE_FILM)) {
            imports(tmdb.url(), "it.read.token").refreshIfDue();
        }
        verify(store).upsert(eq("TMDB"), any());
        verify(store).retireAllBut(List.of("7"));
        verify(store).succeeded("TMDB", NOW);
    }

    @Test
    void anImportYoungerThanADayIsNotRepeated() throws IOException {
        when(store.lastSuccess("TMDB")).thenReturn(Optional.of(NOW.minus(Duration.ofHours(23))));
        try (var tmdb = TmdbStub.with(200, TmdbStub.ONE_FILM)) {
            imports(tmdb.url(), "it.read.token").refreshIfDue();
            assertThat(tmdb.seen).isEmpty();
        }
        verify(store, never()).upsert(any(), any());
    }

    @Test
    void aFailureOnAnEmptyCatalogueFallsBackToTheSamples(CapturedOutput output) throws IOException {
        when(store.isEmpty()).thenReturn(true);
        try (var tmdb = TmdbStub.with(500, "{}")) {
            imports(tmdb.url(), "it.read.token").refreshIfDue();
        }
        verify(store, times(8)).upsert(eq("SAMPLE"), any());
        verify(store, never()).retireAllBut(anyList());
        verify(store, never()).succeeded(any(), any());
        assertThat(output.getAll()).contains("TMDB import failed").doesNotContain("it.read.token");
    }

    @Test
    void aFailureOrAnEmptyAnswerKeepsTheCachedMovies() throws IOException {
        try (var tmdb = TmdbStub.with(200, "{\"results\":[]}")) {
            imports(tmdb.url(), "it.read.token").refreshIfDue();
        }
        verify(store, never()).upsert(any(), any());
        verify(store, never()).retireAllBut(anyList());
        verify(store, never()).succeeded(any(), any());
    }

    @Test
    void aMalformedTokenIsNeverLogged(CapturedOutput output) throws IOException {
        // the JDK client puts a rejected header value into its exception message
        imports("http://127.0.0.1:1", "first-half\nsecond-half").refreshIfDue();

        assertThat(output.getAll()).contains("TMDB import failed").doesNotContain("first-half", "second-half");
    }

    @Test
    void theStoreIsNotTouchedBeforeATick() throws IOException {
        imports("http://127.0.0.1:1", "");
        verifyNoInteractions(store);
    }
}
