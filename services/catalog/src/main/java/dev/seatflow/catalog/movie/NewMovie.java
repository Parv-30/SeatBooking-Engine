package dev.seatflow.catalog.movie;

import java.time.LocalDate;
import java.util.List;

/** A movie as a source (TMDB or the bundled samples) describes it; runtime, date and poster may be unknown. */
public record NewMovie(String sourceId, String title, String overview, String language, List<String> genres,
        Integer runtimeMinutes, LocalDate releaseDate, String posterPath) {}
