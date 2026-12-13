package dev.seatflow.catalog.movie;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** The movie cache: what has been imported, and which movies may get new shows. */
@Component
public class MovieStore {

    private final JdbcTemplate jdbc;

    public MovieStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void upsert(String source, NewMovie m) {
        jdbc.update(con -> {
            var ps = con.prepareStatement("""
                    INSERT INTO movie (movie_id, source, source_id, title, overview, language, genres,
                                       runtime_minutes, release_date, poster_path)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (source, source_id) DO UPDATE SET title = EXCLUDED.title,
                        overview = EXCLUDED.overview, language = EXCLUDED.language, genres = EXCLUDED.genres,
                        runtime_minutes = EXCLUDED.runtime_minutes, release_date = EXCLUDED.release_date,
                        poster_path = EXCLUDED.poster_path, active = true, imported_at = now()""");
            ps.setObject(1, UUID.randomUUID());
            ps.setString(2, source);
            ps.setString(3, m.sourceId());
            ps.setString(4, m.title());
            ps.setString(5, m.overview() == null ? "" : m.overview());
            ps.setString(6, m.language());
            ps.setArray(7, con.createArrayOf("text", m.genres().toArray()));
            ps.setObject(8, m.runtimeMinutes(), Types.INTEGER);
            ps.setObject(9, m.releaseDate(), Types.DATE);
            ps.setString(10, m.posterPath());
            return ps;
        });
    }

    /** After a TMDB import: nothing outside this list gets new shows. Existing shows keep their movie. */
    public void retireAllBut(List<String> tmdbIds) {
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "UPDATE movie SET active = false WHERE NOT (source = 'TMDB' AND source_id = ANY (?))");
            ps.setArray(1, con.createArrayOf("text", tmdbIds.toArray()));
            return ps;
        });
    }

    /** The movies new shows may use, in a stable order. */
    public List<UUID> seedableIds() {
        return jdbc.queryForList("SELECT movie_id FROM movie WHERE active ORDER BY source, source_id", UUID.class);
    }

    public boolean isEmpty() {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT NOT EXISTS (SELECT 1 FROM movie)", Boolean.class));
    }

    public Optional<Instant> lastSuccess(String source) {
        return jdbc.query("SELECT last_success_at FROM import_state WHERE source = ?",
                (rs, i) -> rs.getTimestamp(1).toInstant(), source).stream().findFirst();
    }

    public void succeeded(String source, Instant at) {
        jdbc.update("INSERT INTO import_state (source, last_success_at) VALUES (?, ?) "
                + "ON CONFLICT (source) DO UPDATE SET last_success_at = EXCLUDED.last_success_at",
                source, Timestamp.from(at));
    }
}
