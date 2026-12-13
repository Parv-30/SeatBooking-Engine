# Catalog Service and TMDB Seeding Implementation Plan (sub-project 5)

**Goal:** A Java Catalog service that owns movies, venues, screens, shows and seat layouts, feeds Seat through `catalog.events`, prices bookings in place of the fixture, and offers public search, with real movies from TMDB or a made-up fallback.

**Architecture:** One Spring Boot service on `libs/platform/java` with its own `catalog` schema. One scheduled tick imports movies (TMDB, cached in Postgres) and then creates a rolling week of shows from a bundled seed file; each new show is written with its `ShowUpserted` outbox row in one transaction. Booking reads `GET /internal/v1/shows/{showId}/pricing`. Seat needs no code change: it already consumes `ShowUpserted`.

**Tech Stack:** Java 21, Spring Boot 4.1.3, JdbcTemplate, Flyway, Postgres 16 (full-text search), Kafka through the transactional outbox, JDK `HttpClient`, Testcontainers.

**Spec:** `docs/design/2026-12-06-booking-engine-design.md` (sections 3, 4.5, 6, 7, 10, 11, 12, 13, 15) and `docs/rfcs/0002-booking-and-payment-saga.md` section 4.2.

## Global Constraints

- **Start only after `feat/audit-observability` (sub-project 4) is merged into `main`.** File contents below (Compose, Makefile, CI, `obs.sh`, `.env.example`) are those of that branch. If a quoted line differs, follow the file.
- No change to project-rules.md section 3 invariants, the event envelope or any event schema. The one security change is anonymous `GET` on Catalog's browse routes (Task 4); it needs the owner's yes (open question 1).
- Events only through the outbox: `OutboxWriter.add` inside the business transaction, topic `catalog.events`, partition key and `aggregateId` = `showId`, producer `catalog`, actor `{"catalog","system"}`.
- A show is insert-only once created: no update or delete of `show`, `show_price` or `seat_template`. `show_version` is always `1`.
- Money is integer paise; currency is `INR`.
- Seat ids match `[A-Za-z0-9_.:-]{1,32}` and are rows of 20 (`A1..A20, B1..`), as `layout.GenerateSeatIDs` makes them.
- Show ids match `[A-Za-z0-9_.:-]{1,64}` (deterministic UUIDs).
- The TMDB credential is read only from the `TMDB_API_KEY` variable (env file), sent only in the `Authorization` header, and never logged, put in a URL, committed or set in CI.
- TMDB attribution text, verbatim: `This product uses the TMDB API but is not endorsed or certified by TMDB.`
- Catalog: Hikari pool 10, `mem_limit: 512m`, host port `127.0.0.1:8098` (`CATALOG_HOST_PORT`; e2e `18098`). Roles `catalog_owner` / `catalog_app` and the `CATALOG_*_PASSWORD` variables already exist. Topic `catalog.events` already exists.
- Structured JSON logs only. Timeouts on every outbound call. Forward-only migrations.
- Out of scope (owner): admin screens or APIs for creating or editing shows; editing or cancelling a show on sale. Catalog never publishes `ShowCancelled`.
- Commits: one concern each, explicit pathspecs.

## File Structure

```
services/catalog/
  pom.xml, Dockerfile
  src/main/java/dev/seatflow/catalog/
    CatalogApplication.java, CatalogConfig.java (clock, scheduling), CatalogTick.java
    movie/  NewMovie.java, MovieStore.java, TmdbClient.java, MovieImport.java
    show/   SeedPlan.java, VenueStore.java, ShowSeeder.java
    api/    BrowseController.java, BrowseQueries.java, SearchFilter.java, PricingController.java
  src/main/resources/
    application.yml, sample-movies.json, seed-plan.json
    db/migration/V1__messaging.sql, V2__protect_schema_history.sql, V3__catalog.sql
  src/test/java/dev/seatflow/catalog/...
libs/platform/java/.../security/PublicRead.java          (new)
services/booking/.../pricing/CatalogShowPricing.java, PricingConfig.java (new)
tools/checks/catalog.sh, tools/seed.sh                   (new)
```

---

### Task 1: Catalog service skeleton, deployment and CI

**Files:**
- Create: `services/catalog/pom.xml`, `services/catalog/Dockerfile`, `services/catalog/src/main/java/dev/seatflow/catalog/{CatalogApplication,CatalogConfig}.java`, `src/main/resources/application.yml`, `src/main/resources/db/migration/{V1__messaging,V2__protect_schema_history,V3__catalog}.sql`, `src/test/java/dev/seatflow/catalog/CatalogApplicationIT.java`, `tools/checks/catalog.sh`
- Delete: `services/catalog/.gitkeep`
- Modify: `pom.xml`, `.dockerignore`, `services/{booking,payment,notification}/Dockerfile`, `deploy/compose/docker-compose.yml`, `deploy/compose/docker-compose.e2e.yml`, `deploy/compose/.env.example`, `deploy/compose/obs/prometheus.yml`, `tools/lib.sh`, `tools/checks/obs.sh`, `Makefile`, `.github/workflows/ci.yml`

**Interfaces:**
- Produces: tables below; bean `Clock`; base URL `http://catalog:8080`; `$CATALOG_URL` in `tools/lib.sh`.

- [ ] **Step 1: POM.** `services/catalog/pom.xml`: copy `services/notification/pom.xml`; set `artifactId` and `name` to `seatflow-catalog`; remove the `zxing.version` property and the `spring-boot-starter-mail`, `angus-mail` and two `zxing` dependencies. Keep platform, flyway, postgresql, the test starters and the build section. In the root `pom.xml` add `<module>services/catalog</module>` after `services/notification`.

- [ ] **Step 2: Failing test.** `CatalogApplicationIT`: copy `services/notification/src/test/java/dev/seatflow/notification/NotificationApplicationIT.java` with `SERVICE = "catalog"`, `OTHER_SERVICE = "booking"`, `POOL_SIZE = 10`, `CatalogApplication.class`, add `"--catalog.tick.enabled=false"` to the start arguments, and replace the two history/table assertions with:

```java
        assertThat(history).hasSize(3);
        assertThat(history.get(0)).startsWith("1|messaging|true|");
        assertThat(history.get(1)).startsWith("2|protect schema history|true|");
        assertThat(history.get(2)).startsWith("3|catalog|true|");
        assertThat(asAdmin("SELECT tablename FROM pg_tables WHERE schemaname = 'catalog' ORDER BY tablename"))
                .containsExactly("aggregate_seq", "flyway_schema_history", "import_state", "movie", "outbox",
                        "processed_event", "screen", "seat_template", "show", "show_price", "venue");
```

Run `mvn -B -pl services/catalog -am verify`. Expected: compile failure (no `CatalogApplication`).

- [ ] **Step 3: Application.**

```java
package dev.seatflow.catalog;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Catalog: movies, venues, shows and seat layouts. Web, security and outbox come from seatflow-platform. */
@SpringBootApplication
public class CatalogApplication {

    public static void main(String[] args) {
        SpringApplication.run(CatalogApplication.class, args);
    }
}
```

```java
package dev.seatflow.catalog;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
class CatalogConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
```

`application.yml` (no `seatflow.security.client`: Catalog calls no other service, so it has no Keycloak client):

```yaml
spring:
  application:
    name: catalog
  main:
    banner-mode: "off"
  datasource:
    url: ${CATALOG_DB_URL}
    username: ${CATALOG_DB_USER:catalog_app}
    password: ${CATALOG_DB_PASSWORD}
    hikari:
      maximum-pool-size: 10   # RFC 0002 section 14.2
      connection-timeout: 3000
      data-source-properties:
        connectTimeout: 3
        socketTimeout: 30
  flyway:
    url: ${CATALOG_MIGRATE_DB_URL}
    user: ${CATALOG_MIGRATE_DB_USER:catalog_owner}
    password: ${CATALOG_MIGRATE_DB_PASSWORD}
    default-schema: catalog
    schemas: catalog
    create-schemas: false
  kafka:
    bootstrap-servers: ${KAFKA_BROKERS}
  lifecycle:
    timeout-per-shutdown-phase: 20s
  task:
    scheduling:
      shutdown:
        await-termination: true
        await-termination-period: 20s

server:
  shutdown: graceful

seatflow:
  security:
    issuer: ${KEYCLOAK_ISSUER}
    jwks-url: ${KEYCLOAK_JWKS_URL}
    audience: seatflow-api

management:
  endpoints:
    web:
      exposure:
        include: health,prometheus
      discovery:
        enabled: false
  endpoint:
    health:
      probes:
        enabled: true
      group:
        readiness:
          include: readinessState,db

logging:
  structured:
    format:
      console: logstash
    json:
      add:
        service: catalog
```

- [ ] **Step 4: Migrations.** `V1__messaging.sql` is a byte copy of `libs/platform/java/src/test/resources/db/messaging.sql`. `V2__protect_schema_history.sql`:

```sql
REVOKE INSERT, UPDATE, DELETE ON flyway_schema_history FROM catalog_app;
```

`V3__catalog.sql`:

```sql
CREATE TABLE movie (
  movie_id        uuid PRIMARY KEY,
  source          text NOT NULL CHECK (source IN ('TMDB','SAMPLE')),
  source_id       text NOT NULL,
  title           text NOT NULL,
  overview        text NOT NULL DEFAULT '',
  language        text NOT NULL,
  genres          text[] NOT NULL DEFAULT '{}',
  runtime_minutes int,
  release_date    date,
  poster_path     text,
  active          boolean NOT NULL DEFAULT true,   -- false: no new shows are created for it
  imported_at     timestamptz NOT NULL DEFAULT now(),
  UNIQUE (source, source_id)
);
CREATE INDEX movie_title_fts_idx ON movie USING gin (to_tsvector('simple', title));

CREATE TABLE import_state (
  source          text PRIMARY KEY,
  last_success_at timestamptz NOT NULL
);

CREATE TABLE venue (
  venue_id text PRIMARY KEY,
  name     text NOT NULL,
  city     text NOT NULL,
  timezone text NOT NULL
);

CREATE TABLE screen (
  screen_id      text PRIMARY KEY,
  venue_id       text NOT NULL REFERENCES venue,
  name           text NOT NULL,
  layout_version int  NOT NULL
);

CREATE TABLE seat_template (
  screen_id   text NOT NULL REFERENCES screen,
  seat_id     text NOT NULL,
  row_label   text NOT NULL,
  seat_number int  NOT NULL,
  tier        text NOT NULL,
  PRIMARY KEY (screen_id, seat_id)
);

-- Insert-only: a show on sale is not changed (docs/deferred-scope.md).
CREATE TABLE show (
  show_id        uuid PRIMARY KEY,
  movie_id       uuid NOT NULL REFERENCES movie,
  screen_id      text NOT NULL REFERENCES screen,
  starts_at      timestamptz NOT NULL,
  booking_cutoff timestamptz NOT NULL,
  hot            boolean NOT NULL,
  show_version   bigint NOT NULL DEFAULT 1,
  created_at     timestamptz NOT NULL DEFAULT now(),
  UNIQUE (screen_id, starts_at)
);
CREATE INDEX show_starts_idx ON show (starts_at);
CREATE INDEX show_movie_idx ON show (movie_id, starts_at);

CREATE TABLE show_price (
  show_id     uuid NOT NULL REFERENCES show,
  tier        text NOT NULL,
  price_paise bigint NOT NULL CHECK (price_paise > 0),
  PRIMARY KEY (show_id, tier)
);
```

Run `mvn -B -pl services/catalog -am verify`. Expected: PASS.

- [ ] **Step 5: Image.** `services/catalog/Dockerfile`: copy `services/notification/Dockerfile`, changing the header comment, `COPY services/notification/src/ ...` to `services/catalog/src/`, `-pl services/notification` to `-pl services/catalog`, and the jar path to `services/catalog/target/app.jar`. In all four Java Dockerfiles the POM block must read:

```dockerfile
COPY services/booking/pom.xml services/booking/
COPY services/payment/pom.xml services/payment/
COPY services/notification/pom.xml services/notification/
COPY services/catalog/pom.xml services/catalog/
```

In `.dockerignore` **delete the line `services/catalog`** (the build context excludes it today).

- [ ] **Step 6: Compose.** In `docker-compose.yml`, after the `notification` service (the `*java-otel` anchor must be defined above):

```yaml
  catalog:
    logging: *logging
    build:
      context: ../..
      dockerfile: services/catalog/Dockerfile
    image: seatflow/catalog:dev
    profiles: ["core"]
    depends_on: *java-depends-on
    environment:
      CATALOG_DB_URL: jdbc:postgresql://postgres:5432/${POSTGRES_DB}
      CATALOG_DB_PASSWORD: ${CATALOG_APP_PASSWORD:?CATALOG_APP_PASSWORD must be set}
      CATALOG_MIGRATE_DB_URL: jdbc:postgresql://postgres:5432/${POSTGRES_DB}
      CATALOG_MIGRATE_DB_PASSWORD: ${CATALOG_OWNER_PASSWORD:?CATALOG_OWNER_PASSWORD must be set}
      KAFKA_BROKERS: kafka:19092
      KEYCLOAK_ISSUER: http://localhost:${KEYCLOAK_HOST_PORT:-8080}/realms/seatflow
      KEYCLOAK_JWKS_URL: http://keycloak:8080/realms/seatflow/protocol/openid-connect/certs
      # TMDB "API Read Access Token". Empty: the bundled made-up movies are used.
      TMDB_API_KEY: ${TMDB_API_KEY:-}
      CATALOG_SEED_REPUBLISH: ${CATALOG_SEED_REPUBLISH:-false}
      <<: *java-otel
      OTEL_SERVICE_NAME: catalog
    ports:
      - "127.0.0.1:${CATALOG_HOST_PORT:-8098}:8080"
    mem_limit: 512m
    restart: unless-stopped
    stop_grace_period: 45s
    healthcheck: *java-healthcheck
```

`docker-compose.e2e.yml`: add `catalog:` with `image: sf-e2e/catalog:e2e`. `.env.example`: add `# CATALOG_HOST_PORT=8098         # Catalog on 127.0.0.1` with the other ports, and:

```
# TMDB "API Read Access Token" (themoviedb.org, settings, API). Only here, in your .env: never commit it.
# Unset: Catalog imports made-up movies instead.
# TMDB_API_KEY=
```

`obs/prometheus.yml`: add `- { job_name: catalog, metrics_path: /actuator/prometheus, static_configs: [{ targets: ["catalog:8080"] }] }`. `tools/checks/obs.sh`: add `catalog` to the `for job in ...` list.

- [ ] **Step 7: Makefile.** Add `catalog` to `APP_SERVICES`; add `CATALOG_HOST_PORT TMDB_API_KEY CATALOG_SEED_REPUBLISH` to `E2E_CLEAR`; add `CATALOG_HOST_PORT=18098` to the list in `e2e-env`; add `> bash tools/checks/catalog.sh` to `smoke` **directly before** `bash tools/checks/booking.sh`. In `tools/lib.sh` add `CATALOG_URL="http://127.0.0.1:${CATALOG_HOST_PORT:-8098}"`.

- [ ] **Step 8: Smoke check.** `tools/checks/catalog.sh` (not `check_java_service`: that also expects a Keycloak client):

```bash
#!/usr/bin/env bash
# Catalog smoke check: readiness, auth rules, schema and role isolation.
. "$(dirname "$0")/../lib.sh"
echo "catalog:"

http GET "$CATALOG_URL/actuator/health/readiness"
assert_eq "readiness is 200" "200" "$HTTP_CODE"
http GET "$CATALOG_URL/internal/v1/probe"
assert_eq "no token on /internal/v1/probe is 401" "401" "$HTTP_CODE"
http GET "$CATALOG_URL/internal/v1/probe" "$(kc_user_token customer1)"
assert_eq "customer1 on /internal/v1/probe is 403" "403" "$HTTP_CODE"
assert_succeeds "catalog_app can read its own outbox" \
  sql_as catalog_app "$(pw catalog APP)" "SELECT count(*) FROM outbox"
assert_fails_with "catalog_app cannot CREATE TABLE" "permission denied" \
  sql_as catalog_app "$(pw catalog APP)" "CREATE TABLE smoke_forbidden (id int)"
assert_fails_with "catalog_app cannot read the booking schema" "permission denied" \
  sql_as catalog_app "$(pw catalog APP)" "SELECT * FROM booking.outbox"
assert_fails_with "catalog_app cannot write flyway_schema_history" "permission denied" \
  sql_as catalog_app "$(pw catalog APP)" "DELETE FROM flyway_schema_history WHERE installed_rank < 0"

finish
```

- [ ] **Step 9: CI** (`.github/workflows/ci.yml`):
  - add `services/catalog/pom.xml` under `cache-dependency-path` in the `java`, `compose-smoke` and `test-e2e` jobs;
  - add to the `scan-images` matrix: `- { image: catalog, dockerfile: services/catalog/Dockerfile, context: . }`;
  - update the comments that count images ("eight service images" to nine; "three Java ones" to four).

  `scan` needs no edit: the root `pom.xml` build now includes Catalog, and `tools/ci/trivycoverage` walks every `target/runtime-deps.txt`. `go` is unchanged. No CI job sets `TMDB_API_KEY`.

- [ ] **Step 10: Verify.** `make lint`; `make up`; `make smoke`; `docker build -f services/booking/Dockerfile .`. Expected: all pass, `catalog:` section has 0 failures.

- [ ] **Step 11: Commit** `feat(catalog): service skeleton, schema, image, compose and CI`.

---

### Task 2: Movie import (TMDB with fallback, scheduled)

**Files:**
- Create: `services/catalog/src/main/java/dev/seatflow/catalog/movie/{NewMovie,MovieStore,TmdbClient,MovieImport}.java`, `CatalogTick.java`, `src/main/resources/sample-movies.json`, `src/test/java/dev/seatflow/catalog/{CatalogStack,MovieImportIT}.java`
- Modify: `services/catalog/src/main/resources/application.yml`

**Interfaces:**
- Produces: `record NewMovie(String sourceId, String title, String overview, String language, List<String> genres, Integer runtimeMinutes, LocalDate releaseDate, String posterPath)`; `MovieStore.seedableIds(): List<UUID>` (active movies ordered by source, source_id); `MovieImport.refreshIfDue()`; `CatalogTick.tick()`; test helper `CatalogStack.start(String... args): ConfigurableApplicationContext`.

- [ ] **Step 1: Test harness.** `CatalogStack` holds one static `PostgreSQLContainer` built exactly as `postgres()` in `CatalogApplicationIT` (start it in a static block), and:

```java
    /** A started application on an emptied schema; the tick is off, tests call the beans. */
    static ConfigurableApplicationContext start(String... extra) {
        String db = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/"
                + POSTGRES.getDatabaseName();
        List<String> args = new ArrayList<>(List.of("--server.port=0", "--CATALOG_DB_URL=" + db,
                "--CATALOG_DB_PASSWORD=it-only-password", "--CATALOG_MIGRATE_DB_URL=" + db,
                "--CATALOG_MIGRATE_DB_PASSWORD=it-only-password", "--KAFKA_BROKERS=127.0.0.1:1",
                "--KEYCLOAK_ISSUER=http://127.0.0.1:1/realms/seatflow",
                "--KEYCLOAK_JWKS_URL=http://127.0.0.1:1/certs", "--catalog.tick.enabled=false",
                "--seatflow.outbox.relay.enabled=false"));
        args.addAll(List.of(extra));
        ConfigurableApplicationContext app =
                new SpringApplicationBuilder(CatalogApplication.class).run(args.toArray(String[]::new));
        app.getBean(JdbcTemplate.class).execute("DELETE FROM show_price; DELETE FROM show; DELETE FROM seat_template; "
                + "DELETE FROM screen; DELETE FROM venue; DELETE FROM movie; DELETE FROM import_state; "
                + "DELETE FROM outbox; DELETE FROM aggregate_seq");
        return app;
    }
```

- [ ] **Step 2: Failing test.** `MovieImportIT` with a `com.sun.net.httpserver.HttpServer` stub on `127.0.0.1:0`:

```java
    @Test
    void withoutAKeyTheSampleMoviesAreImportedOnce() {
        try (var app = CatalogStack.start("--TMDB_API_KEY=")) {
            var imports = app.getBean(MovieImport.class);
            imports.refreshIfDue();
            imports.refreshIfDue();
            var jdbc = app.getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM movie WHERE source = 'SAMPLE'", Integer.class))
                    .isEqualTo(8);
        }
    }

    @Test
    void tmdbMoviesReplaceTheSamplesAndTheTokenTravelsOnlyInTheHeader() throws IOException {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer tmdb = stub(seen, 200);
        try (var app = CatalogStack.start("--TMDB_API_KEY=it.read.token",
                "--catalog.tmdb.base-url=http://127.0.0.1:" + tmdb.getAddress().getPort())) {
            var jdbc = app.getBean(JdbcTemplate.class);
            jdbc.update("INSERT INTO movie (movie_id, source, source_id, title, language) "
                    + "VALUES (gen_random_uuid(), 'SAMPLE', 'old', 'Old', 'en')");
            app.getBean(MovieImport.class).refreshIfDue();
            assertThat(jdbc.queryForMap("SELECT title, language, runtime_minutes, genres::text AS genres, active "
                    + "FROM movie WHERE source = 'TMDB'"))
                    .containsEntry("title", "Stub Film").containsEntry("language", "hi")
                    .containsEntry("runtime_minutes", 121).containsEntry("genres", "{Drama}");
            assertThat(jdbc.queryForObject("SELECT active FROM movie WHERE source_id = 'old'", Boolean.class)).isFalse();
            int calls = seen.size();
            app.getBean(MovieImport.class).refreshIfDue(); // fresh for 24 h: no call
            assertThat(seen).hasSize(calls);
            assertThat(seen).allSatisfy(line -> assertThat(line).startsWith("Bearer it.read.token ")
                    .doesNotContain("api_key"));
        } finally {
            tmdb.stop(0);
        }
    }

    @Test
    void aFailingTmdbFallsBackToSamplesAndNeverLogsTheToken(CapturedOutput output) throws IOException {
        HttpServer tmdb = stub(new CopyOnWriteArrayList<>(), 500);
        try (var app = CatalogStack.start("--TMDB_API_KEY=it.read.token",
                "--catalog.tmdb.base-url=http://127.0.0.1:" + tmdb.getAddress().getPort())) {
            app.getBean(MovieImport.class).refreshIfDue();
            assertThat(app.getBean(MovieStore.class).seedableIds()).hasSize(8);
            assertThat(output.getAll()).doesNotContain("it.read.token");
        } finally {
            tmdb.stop(0);
        }
    }

    private static HttpServer stub(List<String> seen, int status) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/3/", exchange -> {
            seen.add(exchange.getRequestHeaders().getFirst("Authorization") + " " + exchange.getRequestURI());
            String body = exchange.getRequestURI().getPath().endsWith("now_playing")
                    ? "{\"results\":[{\"id\":7,\"title\":\"Stub Film\",\"overview\":\"o\",\"original_language\":\"hi\","
                            + "\"poster_path\":\"/p.jpg\",\"release_date\":\"2026-11-01\",\"adult\":false}]}"
                    : "{\"runtime\":121,\"genres\":[{\"id\":18,\"name\":\"Drama\"}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }
```

Annotate the class `@ExtendWith(OutputCaptureExtension.class)`. Run `mvn -B -pl services/catalog -am verify`. Expected: compile failure.

- [ ] **Step 3: Sample data.** `sample-movies.json`: an array of exactly 8 invented films, spread over `en`, `hi`, `ta` and at least four genres. First two entries as the pattern:

```json
[
  {"sourceId":"sample-1","title":"The Last Signal","overview":"A night-shift operator hears a call from a station that closed years ago.","language":"en","genres":["Thriller","Mystery"],"runtimeMinutes":118},
  {"sourceId":"sample-2","title":"Monsoon Tickets","overview":"Two rival booking clerks share one umbrella and one deadline.","language":"hi","genres":["Comedy","Romance"],"runtimeMinutes":132}
]
```

Titles for the other six: `Salt and Orbit` (en, Science Fiction), `Harbour Lights` (en, Drama), `Paper Tigers of Pune` (hi, Action), `The Ninth Row` (en, Horror), `Kaveri Run` (ta, Adventure), `Grandmother's Algorithm` (ta, Family), each with a one-sentence overview and a runtime between 95 and 165.

- [ ] **Step 4: Store.**

```java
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
            ps.setObject(8, m.runtimeMinutes(), java.sql.Types.INTEGER);
            ps.setObject(9, m.releaseDate(), java.sql.Types.DATE);
            ps.setString(10, m.posterPath());
            return ps;
        });
    }

    /** After a TMDB import: nothing outside this list gets new shows. Existing shows keep their movie. */
    @Transactional
    public void retireAllBut(List<String> tmdbIds) {
        jdbc.update(con -> {
            var ps = con.prepareStatement(
                    "UPDATE movie SET active = false WHERE NOT (source = 'TMDB' AND source_id = ANY (?))");
            ps.setArray(1, con.createArrayOf("text", tmdbIds.toArray()));
            return ps;
        });
    }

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
```

- [ ] **Step 5: Client.** The token goes in the header only (a `api_key` query parameter would reach logs and traces).

```java
@Component
public class TmdbClient {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_BODY = 1024 * 1024;
    private static final int MAX_MOVIES = 20;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String baseUrl;
    private final String token;

    public TmdbClient(@Value("${catalog.tmdb.base-url}") String baseUrl, @Value("${catalog.tmdb.token:}") String token) {
        this.baseUrl = baseUrl;
        this.token = token.strip();
    }

    public boolean configured() {
        return !token.isEmpty();
    }

    /** Now playing in India, with runtime and genres. Failures carry a status or a class name, never the request. */
    public List<NewMovie> nowPlaying() throws IOException, InterruptedException {
        List<NewMovie> out = new ArrayList<>();
        for (JsonNode item : get("/3/movie/now_playing?language=en-US&region=IN&page=1").path("results")) {
            if (out.size() == MAX_MOVIES || item.path("adult").asBoolean() || !item.path("id").canConvertToLong()
                    || item.path("title").asText().isBlank()) {
                continue;
            }
            String id = Long.toString(item.path("id").asLong());
            JsonNode detail = get("/3/movie/" + id + "?language=en-US");
            List<String> genres = new ArrayList<>();
            detail.path("genres").forEach(g -> genres.add(g.path("name").asText()));
            String date = item.path("release_date").asText("");
            out.add(new NewMovie(id, item.path("title").asText(), item.path("overview").asText(""),
                    item.path("original_language").asText("en"), genres,
                    detail.path("runtime").asInt(0) > 0 ? detail.path("runtime").asInt() : null,
                    date.matches("\\d{4}-\\d{2}-\\d{2}") ? LocalDate.parse(date) : null,
                    item.path("poster_path").asText("").matches("/[A-Za-z0-9._-]{1,100}")
                            ? item.path("poster_path").asText() : null));
        }
        return out;
    }

    private JsonNode get(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token).header("Accept", "application/json").build();
        // HttpRequest.timeout ends at the headers; get(...) bounds the body too, so a stall cannot hold the tick
        var exchange = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            HttpResponse<byte[]> response = exchange.get(10, TimeUnit.SECONDS);
            if (response.statusCode() != 200) {
                throw new IOException("TMDB answered " + response.statusCode());
            }
            if (response.body().length > MAX_BODY) {
                throw new IOException("TMDB answer too large");
            }
            return JSON.readTree(response.body());
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("TMDB request failed");
        } finally {
            exchange.cancel(true);
        }
    }
}
```

- [ ] **Step 6: Import and tick.**

```java
@Component
public class MovieImport {

    private static final Duration FRESH = Duration.ofHours(24);
    private static final Logger LOG = LoggerFactory.getLogger(MovieImport.class);

    private final TmdbClient tmdb;
    private final MovieStore movies;
    private final Clock clock;
    private final List<NewMovie> samples;

    public MovieImport(TmdbClient tmdb, MovieStore movies, Clock clock) throws IOException {
        this.tmdb = tmdb;
        this.movies = movies;
        this.clock = clock;
        try (InputStream in = new ClassPathResource("sample-movies.json").getInputStream()) {
            // the record has a LocalDate component, which plain Jackson refuses to map
            this.samples = List.of(new ObjectMapper().registerModule(new JavaTimeModule()).readValue(in, NewMovie[].class));
        }
    }

    /** At most one TMDB import a day; a failure keeps the cached rows and is tried again at the next tick. */
    public void refreshIfDue() {
        if (!tmdb.configured()) {
            samples.forEach(m -> movies.upsert("SAMPLE", m));
            return;
        }
        if (movies.lastSuccess("TMDB").filter(at -> at.plus(FRESH).isAfter(clock.instant())).isPresent()) {
            return;
        }
        try {
            List<NewMovie> found = tmdb.nowPlaying();
            if (found.isEmpty()) {
                throw new IOException("TMDB answered with no movies");
            }
            found.forEach(m -> movies.upsert("TMDB", m));
            movies.retireAllBut(found.stream().map(NewMovie::sourceId).toList());
            movies.succeeded("TMDB", clock.instant());
            LOG.atInfo().addKeyValue("movies", found.size()).log("imported movies from TMDB");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            LOG.atWarn().addKeyValue("exceptionType", e.getClass().getName()).log("TMDB import failed");
            if (movies.isEmpty()) {
                samples.forEach(m -> movies.upsert("SAMPLE", m));
            }
        }
    }
}
```

```java
/** The one scheduled job: movies first, because shows need them. */
@Component
@ConditionalOnProperty(name = "catalog.tick.enabled", matchIfMissing = true)
public class CatalogTick {

    private final MovieImport movies;

    public CatalogTick(MovieImport movies) {
        this.movies = movies;
    }

    @Scheduled(fixedDelayString = "${catalog.tick.interval:1h}")
    public void tick() {
        movies.refreshIfDue();
    }
}
```

`application.yml`:

```yaml
catalog:
  tmdb:
    base-url: https://api.themoviedb.org
    token: ${TMDB_API_KEY:}
```

Run `mvn -B -pl services/catalog -am verify`. Expected: PASS.

- [ ] **Step 7: Commit** `feat(catalog): scheduled TMDB import with sample fallback`.

---

### Task 3: Venues, shows, seat layouts and `ShowUpserted`

**Files:**
- Create: `services/catalog/src/main/resources/seed-plan.json`, `show/{SeedPlan,VenueStore,ShowSeeder}.java`, `src/test/java/dev/seatflow/catalog/ShowSeederIT.java`, `tools/seed.sh`
- Modify: `CatalogTick.java`, `Makefile`

**Interfaces:**
- Consumes: `MovieStore.seedableIds()`, `OutboxWriter.add(EventDraft, String topic, String key)`.
- Produces: `ShowSeeder.seed(): int` (shows created), `ShowSeeder.republish(): int`; show id = `UUID.nameUUIDFromBytes((screenId + "|" + startsAt).getBytes(UTF_8))`; `make seed`.

- [ ] **Step 1: Seed data.** `seed-plan.json` (invented venues). `large` is the 500-seat hot-show screen:

```json
{
  "daysAhead": 7,
  "cutoffMinutes": 15,
  "seatsPerRow": 20,
  "slots": ["10:00", "14:00", "18:00", "21:00"],
  "prices": { "PREMIUM": 35000, "GOLD": 25000, "SILVER": 15000 },
  "layouts": {
    "standard": [ {"tier": "PREMIUM", "rows": 2}, {"tier": "GOLD", "rows": 2}, {"tier": "SILVER", "rows": 2} ],
    "large":    [ {"tier": "PREMIUM", "rows": 5}, {"tier": "GOLD", "rows": 10}, {"tier": "SILVER", "rows": 10} ]
  },
  "venues": [
    { "id": "mum-lumen", "name": "Lumen Cineplex", "city": "Mumbai", "timezone": "Asia/Kolkata", "screens": [
      { "id": "mum-lumen-1", "name": "Screen 1", "layout": "standard" },
      { "id": "mum-lumen-2", "name": "Grand Screen", "layout": "large", "hotSlot": "18:00" } ] },
    { "id": "blr-orbit", "name": "Orbit Pictures", "city": "Bengaluru", "timezone": "Asia/Kolkata", "screens": [
      { "id": "blr-orbit-1", "name": "Screen 1", "layout": "standard" },
      { "id": "blr-orbit-2", "name": "Screen 2", "layout": "standard" } ] },
    { "id": "del-marigold", "name": "Marigold Talkies", "city": "Delhi", "timezone": "Asia/Kolkata", "screens": [
      { "id": "del-marigold-1", "name": "Screen 1", "layout": "standard" },
      { "id": "del-marigold-2", "name": "Screen 2", "layout": "standard" } ] }
  ]
}
```

- [ ] **Step 2: Failing test.** `ShowSeederIT` with a fixed clock is not needed; assert on the real one:

```java
    @Test
    void seedsAWeekOfShowsOnceEachWithItsEvent() throws Exception {
        try (var app = CatalogStack.start("--TMDB_API_KEY=")) {
            app.getBean(MovieImport.class).refreshIfDue();
            var seeder = app.getBean(ShowSeeder.class);
            var jdbc = app.getBean(JdbcTemplate.class);
            int created = seeder.seed();
            assertThat(created).isBetween(6 * 4 * 6, 6 * 4 * 7); // today's past slots are skipped
            assertThat(seeder.seed()).isZero();
            assertThat(count(jdbc, "show")).isEqualTo(created);
            assertThat(count(jdbc, "outbox")).isEqualTo(created);
            assertThat(count(jdbc, "show_price")).isEqualTo(created * 3);

            String body = jdbc.queryForObject("SELECT o.body::text FROM outbox o JOIN show s "
                    + "ON o.key = s.show_id::text WHERE s.hot LIMIT 1", String.class);
            JsonNode event = new ObjectMapper().readTree(body);
            assertThat(event.path("type").asText()).isEqualTo("ShowUpserted");
            assertThat(event.path("producer").asText()).isEqualTo("catalog");
            assertThat(event.path("aggregateSeq").asInt()).isEqualTo(1);
            assertThat(event.path("payload").path("status").asText()).isEqualTo("OPEN");
            assertThat(event.path("payload").path("showVersion").asInt()).isEqualTo(1);
            assertThat(event.path("payload").path("seatIds")).hasSize(500);
            assertThat(event.path("payload").path("seatIds").get(0).asText()).isEqualTo("A1");
        }
    }

    @Test
    void republishRepeatsUpcomingShowsUnderNewEventIds() {
        try (var app = CatalogStack.start("--TMDB_API_KEY=")) {
            app.getBean(MovieImport.class).refreshIfDue();
            var seeder = app.getBean(ShowSeeder.class);
            var jdbc = app.getBean(JdbcTemplate.class);
            int created = seeder.seed();
            assertThat(seeder.republish()).isEqualTo(created);
            assertThat(count(jdbc, "outbox")).isEqualTo(created * 2);
            assertThat(jdbc.queryForObject("SELECT count(DISTINCT event_id) FROM outbox", Integer.class))
                    .isEqualTo(created * 2);
        }
    }

    private static int count(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
```

Run the module's verify. Expected: compile failure.

- [ ] **Step 3: Plan and venues.**

```java
public record SeedPlan(int daysAhead, int cutoffMinutes, int seatsPerRow, List<String> slots,
        Map<String, Long> prices, Map<String, List<Block>> layouts, List<Venue> venues) {

    public record Block(String tier, int rows) {}
    public record Venue(String id, String name, String city, String timezone, List<Screen> screens) {}
    public record Screen(String id, String name, String layout, String hotSlot) {}
    public record Seat(String seatId, String row, int number, String tier) {}

    /** Rows A.., front to back in the order of the blocks: the ids seat-cli also generates. */
    public List<Seat> seats(String layout) {
        List<Seat> out = new ArrayList<>();
        int row = 0;
        for (Block block : layouts.get(layout)) {
            for (int r = 0; r < block.rows(); r++, row++) {
                String label = String.valueOf((char) ('A' + row)); // at most 26 rows, checked at load
                for (int n = 1; n <= seatsPerRow; n++) {
                    out.add(new Seat(label + n, label, n, block.tier()));
                }
            }
        }
        return out;
    }

    public static SeedPlan load() {
        try (InputStream in = new ClassPathResource("seed-plan.json").getInputStream()) {
            SeedPlan plan = new ObjectMapper().readValue(in, SeedPlan.class);
            plan.layouts().values().forEach(blocks -> {
                if (blocks.stream().mapToInt(Block::rows).sum() > 26
                        || blocks.stream().anyMatch(b -> !plan.prices().containsKey(b.tier()))) {
                    throw new IllegalStateException("seed plan: a layout has too many rows or an unpriced tier");
                }
            });
            return plan;
        } catch (IOException e) {
            throw new IllegalStateException("seed plan cannot be read", e);
        }
    }
}
```

`VenueStore.ensure(SeedPlan)` (`@Component`, `@Transactional`): for each venue `INSERT INTO venue ... ON CONFLICT DO NOTHING`; for each screen `INSERT INTO screen (screen_id, venue_id, name, layout_version) VALUES (?, ?, ?, 1) ON CONFLICT DO NOTHING`, then `jdbc.batchUpdate` of `INSERT INTO seat_template (screen_id, seat_id, row_label, seat_number, tier) VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING` over `plan.seats(screen.layout())`.

- [ ] **Step 4: Seeder.**

```java
@Component
public class ShowSeeder {

    static final String TOPIC = "catalog.events";
    private static final Actor SYSTEM = new Actor("catalog", "system");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final VenueStore venues;
    private final MovieStore movies;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final SeedPlan plan = SeedPlan.load();

    public ShowSeeder(JdbcTemplate jdbc, VenueStore venues, MovieStore movies, OutboxWriter outbox,
            PlatformTransactionManager transactions, Clock clock) {
        this.jdbc = jdbc;
        this.venues = venues;
        this.movies = movies;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    /** Creates the missing shows of the coming days. One transaction per show: row, prices and event together. */
    public int seed() {
        venues.ensure(plan);
        List<UUID> films = movies.seedableIds();
        if (films.isEmpty()) {
            return 0;
        }
        Instant now = clock.instant();
        int created = 0;
        int screenIndex = 0;
        for (SeedPlan.Venue venue : plan.venues()) {
            ZoneId zone = ZoneId.of(venue.timezone());
            LocalDate today = LocalDate.ofInstant(now, zone);
            for (SeedPlan.Screen screen : venue.screens()) {
                for (int d = 0; d < plan.daysAhead(); d++) {
                    LocalDate day = today.plusDays(d);
                    for (int s = 0; s < plan.slots().size(); s++) {
                        String slot = plan.slots().get(s);
                        Instant startsAt = ZonedDateTime.of(day, LocalTime.parse(slot), zone).toInstant();
                        Instant cutoff = startsAt.minus(Duration.ofMinutes(plan.cutoffMinutes()));
                        if (!cutoff.isAfter(now)) {
                            continue;
                        }
                        UUID film = films.get((int) Math.floorMod(
                                day.toEpochDay() * plan.slots().size() + s + screenIndex, (long) films.size()));
                        if (create(screen, film, startsAt, cutoff, slot.equals(screen.hotSlot()))) {
                            created++;
                        }
                    }
                }
                screenIndex++;
            }
        }
        return created;
    }

    private boolean create(SeedPlan.Screen screen, UUID film, Instant startsAt, Instant cutoff, boolean hot) {
        UUID showId = UUID.nameUUIDFromBytes((screen.id() + "|" + startsAt).getBytes(StandardCharsets.UTF_8));
        return Boolean.TRUE.equals(tx.execute(status -> {
            int inserted = jdbc.update("INSERT INTO show (show_id, movie_id, screen_id, starts_at, booking_cutoff, hot) "
                    + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                    showId, film, screen.id(), Timestamp.from(startsAt), Timestamp.from(cutoff), hot);
            if (inserted == 0) {
                return false;
            }
            plan.layouts().get(screen.layout()).forEach(block -> jdbc.update(
                    "INSERT INTO show_price (show_id, tier, price_paise) VALUES (?, ?, ?)",
                    showId, block.tier(), plan.prices().get(block.tier())));
            publish(showId, screen.id(), hot);
            return true;
        }));
    }

    /** Sends every upcoming show again, same version: repairs a Seat that lost its rows. Seat ignores the rest. */
    public int republish() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT show_id, screen_id, hot FROM show WHERE booking_cutoff > ? ORDER BY starts_at, show_id",
                Timestamp.from(clock.instant()));
        rows.forEach(row -> tx.executeWithoutResult(status -> publish((UUID) row.get("show_id"),
                (String) row.get("screen_id"), (Boolean) row.get("hot"))));
        return rows.size();
    }

    private void publish(UUID showId, String screenId, boolean hot) {
        ObjectNode payload = JSON.createObjectNode().put("showId", showId.toString()).put("showVersion", 1)
                .put("status", "OPEN").put("hot", hot).put("layoutVersion", 1);
        ArrayNode seats = payload.putArray("seatIds");
        jdbc.queryForList("SELECT seat_id FROM seat_template WHERE screen_id = ? "
                + "ORDER BY row_label, seat_number", String.class, screenId).forEach(seats::add);
        outbox.add(new EventDraft("ShowUpserted", showId.toString(), SYSTEM, null, payload.toString()),
                TOPIC, showId.toString());
    }
}
```

- [ ] **Step 5: Tick.** `CatalogTick` gets the seeder and the republish switch:

```java
    private final MovieImport movies;
    private final ShowSeeder shows;
    private boolean republish;

    public CatalogTick(MovieImport movies, ShowSeeder shows,
            @Value("${CATALOG_SEED_REPUBLISH:false}") boolean republish) {
        this.movies = movies;
        this.shows = shows;
        this.republish = republish;
    }

    @Scheduled(fixedDelayString = "${catalog.tick.interval:1h}")
    public void tick() {
        movies.refreshIfDue();
        int created = shows.seed();
        if (created > 0) {
            LOG.atInfo().addKeyValue("shows", created).log("shows created");
        }
        if (republish) {
            LOG.atInfo().addKeyValue("shows", shows.republish()).log("shows republished");
            republish = false;
        }
    }
```

Run the module's verify. Expected: PASS.

- [ ] **Step 6: `make seed`.** `tools/seed.sh`:

```bash
#!/usr/bin/env bash
# Runs the Catalog seed now, sends every upcoming show to Seat again, and waits until Seat has them.
. "$(dirname "$0")/lib.sh"
echo "seed:"

CATALOG_SEED_REPUBLISH=true compose --profile core up -d --no-deps --force-recreate --wait catalog

missing() {
  sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" "SELECT count(*) FROM catalog.show c WHERE c.booking_cutoff > now()
    AND NOT EXISTS (SELECT 1 FROM seat.show_state s WHERE s.show_id = c.show_id::text)"
}
seeded() {
  [ "$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" "SELECT count(*) FROM catalog.show")" != 0 ] && [ "$(missing)" = 0 ]
}
assert_succeeds "Seat knows every upcoming show" wait_for 120 seeded
finish
```

Makefile (add `seed` to `.PHONY`, and `tools/seed.sh` to the `bash -n` line of `lint`):

```make
seed: env ## create missing shows now and send every upcoming show to Seat again (make up first)
> bash tools/seed.sh
```

Run `make up && make seed`. Expected: `ok Seat knows every upcoming show`. This is the end-to-end proof that Seat's existing `seat-service-catalog` consumer accepts Catalog's events; Seat needs no code change.

- [ ] **Step 7: Commit** `feat(catalog): seed venues and shows, publish ShowUpserted`.

---

### Task 4: Public list and search

**Files:**
- Create: `libs/platform/java/src/main/java/dev/seatflow/platform/security/PublicRead.java`, `services/catalog/.../api/{SearchFilter,BrowseQueries,BrowseController}.java`, `services/catalog/src/test/java/dev/seatflow/catalog/BrowseIT.java`
- Modify: `libs/platform/java/.../security/ResourceServerAutoConfiguration.java`, `libs/platform/java/src/test/java/dev/seatflow/platform/security/ResourceServerTest.java`

**Interfaces:**
- Produces: `public record PublicRead(String path)`; `GET /v1/movies`, `/v1/movies/{movieId}`, `/v1/shows`, `/v1/shows/{showId}`, `/v1/cities`.

Query parameters (all optional): `q` (title, at most 100 chars), `city`, `date` (`YYYY-MM-DD`, in the venue's time zone), `genre`, `language` (ISO 639-1), `minPricePaise`, `maxPricePaise` (a show matches when any tier price is in range), `movieId` (shows only), `page` (0..1000), `size` (1..50, default 20). Only shows before their booking cutoff are listed.

- [ ] **Step 1: Failing platform test.** In `ResourceServerTest`, following its existing app set-up, register `@Bean PublicRead open() { return new PublicRead("/v1/open/**"); }` in a test application and assert: `GET /v1/open/x` without a token is 404 (let through, no route); `HEAD /v1/open/x` is 404; `POST /v1/open/x` without a token is 401; `GET /v1/other` without a token is 401; `GET /v1/open/x` with a garbage bearer token is 401. Also a plain test:

```java
    @Test
    void onlyVersionedPublicPathsCanBeOpened() {
        for (String path : List.of("/internal/v1/x", "/admin/x", "/**", "/v1", "x")) {
            assertThatThrownBy(() -> new PublicRead(path)).isInstanceOf(IllegalArgumentException.class);
        }
    }
```

Run `mvn -B -pl libs/platform/java -am verify`. Expected: compile failure.

- [ ] **Step 2: Platform change.**

```java
package dev.seatflow.platform.security;

/**
 * A route a service declares open to anonymous {@code GET} and {@code HEAD}: public reference data only, nothing
 * that belongs to a user. Every other method on it still needs a token. A request that does carry a token has it
 * validated as anywhere else.
 */
public record PublicRead(String path) {

    public PublicRead {
        if (path == null || !path.startsWith("/v1/")) {
            throw new IllegalArgumentException("a public read path starts with /v1/");
        }
    }
}
```

In `ResourceServerAutoConfiguration`: add `ObjectProvider<PublicRead> publicReads` to `platformSecurityFilterChain`, pass `publicReads.orderedStream().toList()` to `authorization(...)`, build matchers there:

```java
        List<RequestMatcher> open = publicReads.stream()
                .flatMap(p -> java.util.stream.Stream.of(
                        (RequestMatcher) paths.matcher(HttpMethod.GET, p.path()), paths.matcher(HttpMethod.HEAD, p.path())))
                .toList();
```

and add `|| open.stream().anyMatch(m -> m.matches(request))` to the permit condition beside `health.matches(request)`. Add one sentence about `PublicRead` to the class Javadoc. Run the platform tests. Expected: PASS.

- [ ] **Step 3: Failing Catalog test.** `BrowseIT` inserts its own rows (not the seeder), so the expectations are exact. Two venues (Mumbai, Delhi), two movies (`Monsoon Tickets` hi Comedy; `Salt and Orbit` en Science Fiction), three shows two days ahead (Mumbai/Monsoon at 25000, Delhi/Salt at 15000, Mumbai/Salt at 35000) and one past show. Call over HTTP without a token and assert:

```java
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "''                                  | 3",
            "city=mumbai                         | 2",
            "q=mons                              | 1",
            "q=salt+orb                          | 2",
            "genre=comedy                        | 1",
            "language=en                         | 2",
            "minPricePaise=20000                 | 2",
            "maxPricePaise=20000                 | 1",
            "city=Delhi&q=monsoon                | 0",
            "q=%27%29%3B--                       | 0"
    })
    void filtersShows(String query, int expected) throws Exception {
        assertThat(json("/v1/shows?" + query).path("items")).hasSize(expected);
    }
```

plus: `date=` of the shows' local date returns 3 and the day after returns 0; `/v1/movies?city=Delhi` returns exactly `Salt and Orbit`; `/v1/shows/{id}` returns `prices` and as many `seats` as the screen's template, each with `seatId`, `row`, `number`, `tier`; `/v1/shows/{random uuid}` and `/v1/shows/abc` are 404 `SHOW_NOT_FOUND`; `size=51` and `minPricePaise=2&maxPricePaise=1` are 400; with a TMDB-source movie the list answer has `attribution`, with only samples it is null. Run. Expected: FAIL with 401.

- [ ] **Step 4: Implement.**

```java
package dev.seatflow.catalog.api;

public record SearchFilter(String q, String city, LocalDate date, String genre, String language,
        Long minPricePaise, Long maxPricePaise, UUID movieId, int page, int size) {

    public SearchFilter {
        if (page < 0 || page > 1000 || size < 1 || size > 50 || tooLong(q) || tooLong(city) || tooLong(genre)
                || tooLong(language) || (minPricePaise != null && maxPricePaise != null
                        && minPricePaise > maxPricePaise)) {
            throw new ApiException(400, "INVALID_REQUEST");
        }
    }

    private static boolean tooLong(String s) {
        return s != null && s.length() > 100;
    }

    /** Every word as a prefix, joined by AND; only letters, marks and digits reach to_tsquery. */
    String tsQuery() {
        return Arrays.stream(q.split("[^\\p{L}\\p{M}\\p{N}]+")).filter(w -> !w.isEmpty()).map(w -> w + ":*")
                .collect(Collectors.joining(" & "));
    }
}
```

`BrowseQueries` (`@Repository`), the shared filter:

```java
    private static final String FROM = " FROM show s JOIN movie m ON m.movie_id = s.movie_id "
            + "JOIN screen sc ON sc.screen_id = s.screen_id JOIN venue v ON v.venue_id = sc.venue_id ";

    private String where(SearchFilter f, List<Object> args) {
        StringBuilder sql = new StringBuilder(" WHERE s.booking_cutoff > ?");
        args.add(Timestamp.from(clock.instant()));
        if (f.q() != null && !f.q().isBlank()) {
            String query = f.tsQuery();
            if (query.isEmpty()) {
                sql.append(" AND false");
            } else {
                sql.append(" AND to_tsvector('simple', m.title) @@ to_tsquery('simple', ?)");
                args.add(query);
            }
        }
        if (f.city() != null) {
            sql.append(" AND lower(v.city) = lower(?)");
            args.add(f.city());
        }
        if (f.date() != null) {
            sql.append(" AND (s.starts_at AT TIME ZONE v.timezone)::date = ?");
            args.add(java.sql.Date.valueOf(f.date()));
        }
        if (f.genre() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM unnest(m.genres) g WHERE lower(g) = lower(?))");
            args.add(f.genre());
        }
        if (f.language() != null) {
            sql.append(" AND m.language = lower(?)");
            args.add(f.language());
        }
        if (f.minPricePaise() != null || f.maxPricePaise() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM show_price p WHERE p.show_id = s.show_id "
                    + "AND p.price_paise BETWEEN ? AND ?)");
            args.add(f.minPricePaise() == null ? 0L : f.minPricePaise());
            args.add(f.maxPricePaise() == null ? Long.MAX_VALUE : f.maxPricePaise());
        }
        if (f.movieId() != null) {
            sql.append(" AND s.movie_id = ?");
            args.add(f.movieId());
        }
        return sql.toString();
    }
```

and its methods:

- `List<MovieView> movies(SearchFilter f)`: `SELECT DISTINCT m.movie_id, m.source, m.title, m.overview, m.language, m.genres, m.runtime_minutes, m.release_date, m.poster_path` + FROM + where + ` ORDER BY m.title, m.movie_id LIMIT ? OFFSET ?` with `size + 1` and `page * size` (the extra row sets `hasMore`).
- `Optional<MovieView> movie(UUID id)`: the same columns from `movie` alone.
- `List<ShowView> shows(SearchFilter f)`: `SELECT s.show_id, s.show_version, s.movie_id, m.title, m.source, v.venue_id, v.name, v.city, v.timezone, sc.name, s.starts_at, s.hot, (SELECT min(price_paise) FROM show_price p WHERE p.show_id = s.show_id), (SELECT max(price_paise) FROM show_price p WHERE p.show_id = s.show_id)` + FROM + where + ` ORDER BY s.starts_at, s.show_id LIMIT ? OFFSET ?`.
- `Optional<ShowDetail> show(UUID id)`: the `shows` columns with `WHERE s.show_id = ?` (no cutoff filter), then `SELECT tier, price_paise FROM show_price WHERE show_id = ?` and `SELECT t.seat_id, t.row_label, t.seat_number, t.tier FROM seat_template t JOIN show s ON s.screen_id = t.screen_id WHERE s.show_id = ? ORDER BY t.row_label, t.seat_number`.
- `List<String> cities()`: `SELECT DISTINCT city FROM venue ORDER BY city`.

Records: `MovieView(UUID movieId, String title, String overview, String language, List<String> genres, Integer runtimeMinutes, LocalDate releaseDate, String posterUrl)` where `posterUrl` is `"https://image.tmdb.org/t/p/w500" + posterPath` or null; `ShowView(UUID showId, long showVersion, UUID movieId, String movieTitle, String venueId, String venueName, String city, String venueTz, String screenName, Instant startsAt, boolean hot, String currency, long minPricePaise, long maxPricePaise)`; `ShowDetail(ShowView show, Map<String, Long> prices, List<SeedPlan.Seat> seats)`; `Page<T>(List<T> items, int page, int size, boolean hasMore, String attribution)`. `attribution` is the TMDB sentence when any returned row has `source = 'TMDB'`, else null; `movie(id)` returns `Page`-free `MovieDetail(MovieView movie, String attribution)`.

`BrowseController`:

```java
@RestController
@RequestMapping("/v1")
public class BrowseController {

    @Bean
    static PublicRead openMovies() {
        return new PublicRead("/v1/movies/**");
    }

    @Bean
    static PublicRead openShows() {
        return new PublicRead("/v1/shows/**");
    }

    @Bean
    static PublicRead openCities() {
        return new PublicRead("/v1/cities");
    }

    // @GetMapping("/movies"), "/movies/{movieId}", "/shows", "/shows/{showId}", "/cities":
    // every @RequestParam is required = false (page default "0", size default "20"); they build a SearchFilter.
    // An id that is not a UUID, or unknown, is ApiException(404, "MOVIE_NOT_FOUND" | "SHOW_NOT_FOUND").
}
```

- [ ] **Step 5:** `mvn -B -pl services/catalog -am verify`, expected PASS. Append to `tools/checks/catalog.sh` before `finish`:

```bash
http GET "$CATALOG_URL/v1/cities"
assert_eq "browse needs no token" "200" "$HTTP_CODE"
listed() { http GET "$CATALOG_URL/v1/shows?city=Mumbai&size=5"; [ -n "$(printf '%s' "$HTTP_BODY" | jget items.0.showId)" ]; }
assert_succeeds "seeded shows are searchable" wait_for 60 listed
http POST "$CATALOG_URL/v1/shows" "" '{}'
assert_eq "POST on a public route still needs a token" "401" "$HTTP_CODE"
```

- [ ] **Step 6: Commit** `feat(platform,catalog): public browse and search`.

---

### Task 5: Internal pricing endpoint

**Files:**
- Create: `services/catalog/.../api/PricingController.java`, `src/test/java/dev/seatflow/catalog/PricingIT.java`

**Interfaces:**
- Produces: `GET /internal/v1/shows/{showId}/pricing` for `azp=seatflow-booking` only, answering 200 with `{showVersion, status, startsAtUtc, venueTz, currency, tiers: {tier: paise}, seatTiers: {seatId: tier}}` (the fields of Booking's `ShowPricing`), `status` = `ON_SALE` before the booking cutoff and `CLOSED` from then on; 404 `SHOW_NOT_FOUND`.

- [ ] **Step 1: Failing test.** `PricingIT`: start with `TestIssuer` tokens the way the platform's `ResourceServerTest` does (add the platform `test-jar` only if it already publishes one; otherwise copy `TestIssuer` into the Catalog test sources) and set `--KEYCLOAK_ISSUER` / `--KEYCLOAK_JWKS_URL` to it. Seed with `MovieImport` and `ShowSeeder`, then assert: no token 401; a `customer` token 403; a `service` token with `azp=seatflow-notification` 403; with `azp=seatflow-booking` 200 whose `seatTiers` size equals the screen's seat count, every value is a key of `tiers`, `status` is `ON_SALE`, `currency` `INR`; after `UPDATE show SET booking_cutoff = now() - interval '1 second'` (run as the app role in the test) the status is `CLOSED`; a random UUID and `nope` are 404 `SHOW_NOT_FOUND`. Run. Expected: FAIL (404 on the good call).

- [ ] **Step 2: Implement.**

```java
@RestController
public class PricingController {

    public record Pricing(long showVersion, String status, Instant startsAtUtc, String venueTz, String currency,
            Map<String, Long> tiers, Map<String, String> seatTiers) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public PricingController(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Bean
    static AccessRule bookingOnly() {
        return AccessRule.callers(null, "/internal/v1/shows/*/pricing", "seatflow-booking");
    }

    private record Head(long version, Instant startsAt, Instant cutoff, String venueTz, String screenId) {}

    @GetMapping("/internal/v1/shows/{showId}/pricing")
    public Pricing pricing(@PathVariable String showId) {
        UUID id = parse(showId);
        Head head = jdbc.query("SELECT s.show_version, s.starts_at, s.booking_cutoff, v.timezone, s.screen_id "
                + "FROM show s JOIN screen sc ON sc.screen_id = s.screen_id JOIN venue v ON v.venue_id = sc.venue_id "
                + "WHERE s.show_id = ?",
                (rs, i) -> new Head(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getTimestamp(3).toInstant(),
                        rs.getString(4), rs.getString(5)), id)
                .stream().findFirst().orElseThrow(() -> new ApiException(404, "SHOW_NOT_FOUND"));
        Map<String, Long> tiers = new HashMap<>();
        jdbc.query("SELECT tier, price_paise FROM show_price WHERE show_id = ?",
                (RowCallbackHandler) rs -> tiers.put(rs.getString(1), rs.getLong(2)), id);
        Map<String, String> seats = new LinkedHashMap<>();
        jdbc.query("SELECT seat_id, tier FROM seat_template WHERE screen_id = ? ORDER BY row_label, seat_number",
                (RowCallbackHandler) rs -> seats.put(rs.getString(1), rs.getString(2)), head.screenId());
        return new Pricing(head.version(), clock.instant().isBefore(head.cutoff()) ? "ON_SALE" : "CLOSED",
                head.startsAt(), head.venueTz(), "INR", tiers, seats);
    }

    private static UUID parse(String showId) {
        try {
            return UUID.fromString(showId);
        } catch (IllegalArgumentException e) {
            throw new ApiException(404, "SHOW_NOT_FOUND");
        }
    }
}
```

(If Spring rejects the static `@Bean` on a controller in Task 4 or here, move the beans to `CatalogConfig`.)

- [ ] **Step 3:** run the module's verify, expected PASS. **Commit** `feat(catalog): internal pricing endpoint for Booking`.

---

### Task 6: Booking prices from Catalog

**Files:**
- Create: `services/booking/src/main/java/dev/seatflow/booking/pricing/{CatalogShowPricing,PricingConfig}.java`, `src/test/java/dev/seatflow/booking/pricing/CatalogShowPricingTest.java`
- Modify: `pricing/FixtureShowPricing.java`, `pricing/ShowPricingPort.java` (Javadoc), `application.yml`, `pricing/FixtureShowPricingTest.java`, `deploy/compose/docker-compose.yml`
- Delete: `services/booking/src/main/resources/pricing-fixture.json`

**Interfaces:**
- Consumes: Task 5's endpoint.
- Produces: `ShowPricingPort.get` backed by Catalog unless `booking.pricing.fixture` (`BOOKING_PRICING_FIXTURE`) names a file; `503 PRICING_UNAVAILABLE` when Catalog cannot answer (RFC 0002 F27: nothing written). The e2e and load-test overrides set the file and are unchanged.

- [ ] **Step 1: Failing test.** `CatalogShowPricingTest` with a JDK `HttpServer` stub and a `ServiceTokenProvider` pointed at a `/token` context of the same stub that answers `{"access_token":"t","expires_in":300}`:

```java
    @Test
    void readsCatalogsAnswerWithTheServiceToken() {
        reply(200, "{\"showVersion\":1,\"status\":\"ON_SALE\",\"startsAtUtc\":\"2030-01-01T10:00:00Z\","
                + "\"venueTz\":\"Asia/Kolkata\",\"currency\":\"INR\",\"tiers\":{\"GOLD\":25000},"
                + "\"seatTiers\":{\"A1\":\"GOLD\"}}");
        ShowPricing found = pricing.get("s1");
        assertThat(found.tiers()).containsEntry("GOLD", 25000L);
        assertThat(found.onSale()).isTrue();
        assertThat(lastAuthorization).isEqualTo("Bearer t");
        assertThat(lastPath).isEqualTo("/internal/v1/shows/s1/pricing");
    }

    @Test
    void anUnknownShowIs404AndEverythingElseIs503() {
        reply(404, "{}");
        assertThatThrownBy(() -> pricing.get("s1")).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("SHOW_NOT_FOUND"));
        for (var bad : List.of(Map.entry(500, "{}"), Map.entry(403, "{}"), Map.entry(200, "not json"),
                Map.entry(200, "{\"showVersion\":1}"))) {
            reply(bad.getKey(), bad.getValue());
            assertThatThrownBy(() -> pricing.get("s1")).isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.status()).isEqualTo(503);
                assertThat(e.code()).isEqualTo("PRICING_UNAVAILABLE");
            });
        }
    }
```

Run `mvn -B -pl services/booking -am test`. Expected: compile failure.

- [ ] **Step 2: Client** (follows `notification/BookingClient`: token, correlation and trace headers, breaker, bulkhead):

```java
public class CatalogShowPricing implements ShowPricingPort {

    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());
    private static final int MAX_BODY = 1024 * 1024;

    private final HttpClient http;
    private final String baseUrl;
    private final Duration readTimeout;
    private final ObjectProvider<ServiceTokenProvider> tokens;
    private final CircuitBreaker breaker;
    private final Bulkhead bulkhead;

    public CatalogShowPricing(String baseUrl, Duration connectTimeout, Duration readTimeout,
            ObjectProvider<ServiceTokenProvider> tokens, CircuitBreaker breaker, Bulkhead bulkhead) {
        this.baseUrl = baseUrl;
        this.readTimeout = readTimeout;
        this.tokens = tokens;
        this.breaker = breaker;
        this.bulkhead = bulkhead;
        this.http = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    }

    private record Answer(int status, byte[] body) {}

    @Override
    public ShowPricing get(String showId) {
        Callable<Answer> call = () -> {
            Answer answer = send(showId);
            if (answer.status() >= 500) {
                throw new IOException("catalog " + answer.status()); // counted by the breaker
            }
            return answer;
        };
        Answer answer;
        try {
            answer = Bulkhead.decorateCallable(bulkhead, CircuitBreaker.decorateCallable(breaker, call)).call();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (Exception e) {
            throw unavailable();
        }
        if (answer.status() == 404) {
            throw new ApiException(404, "SHOW_NOT_FOUND");
        }
        if (answer.status() == 401) {
            tokens.ifAvailable(ServiceTokenProvider::invalidate);
        }
        if (answer.status() != 200 || answer.body().length > MAX_BODY) {
            throw unavailable();
        }
        return parse(answer.body());
    }

    private Answer send(String showId) throws Exception {
        HttpRequest.Builder request = HttpRequest
                .newBuilder(URI.create(baseUrl + "/internal/v1/shows/" + showId + "/pricing"))
                .timeout(readTimeout).header("Authorization", "Bearer " + tokens.getObject().token())
                .header("Accept", "application/json");
        String correlationId = MDC.get(CorrelationFilter.CORRELATION_ID);
        if (correlationId != null && !correlationId.isBlank()) {
            request.header(CorrelationFilter.HEADER, correlationId);
        }
        // the whole exchange, body included, is bounded
        var exchange = http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        try {
            var response = exchange.get(readTimeout.toMillis(), TimeUnit.MILLISECONDS);
            return new Answer(response.statusCode(), response.body());
        } finally {
            exchange.cancel(true);
        }
    }

    private static ShowPricing parse(byte[] body) {
        try {
            ShowPricing p = JSON.readValue(body, ShowPricing.class);
            if (p.status() == null || p.startsAtUtc() == null || p.venueTz() == null || !"INR".equals(p.currency())
                    || p.tiers().isEmpty() || p.seatTiers().isEmpty()
                    || p.tiers().values().stream().anyMatch(v -> v < 1 || v > FixtureShowPricing.MAX_TIER_PAISE)) {
                throw unavailable();
            }
            return p;
        } catch (IOException | RuntimeException e) {
            throw unavailable(); // ApiException thrown above passes through here as the same 503
        }
    }

    private static ApiException unavailable() {
        return new ApiException(503, "PRICING_UNAVAILABLE");
    }
}
```

`CreateBooking` already calls the port outside any transaction and after replay lookup, so `showId` is validated against `SAFE_ID` before it reaches the URL.

- [ ] **Step 3: Wiring.** Remove `@Component`, `@Autowired` and `@Value` from `FixtureShowPricing`; its `load` reads only `Files.newInputStream(Path.of(path))`; update its Javadoc (test and load-test stand-in for Catalog).

```java
@Configuration
class PricingConfig {

    @Bean
    ShowPricingPort showPricingPort(@Value("${booking.pricing.fixture:}") String fixture, Clock clock,
            @Value("${catalog.base-url}") String baseUrl,
            @Value("${catalog.connect-timeout}") Duration connectTimeout,
            @Value("${catalog.read-timeout}") Duration readTimeout,
            ObjectProvider<ServiceTokenProvider> tokens, CircuitBreakerRegistry breakers, BulkheadRegistry bulkheads) {
        return fixture.isBlank()
                ? new CatalogShowPricing(baseUrl, connectTimeout, readTimeout, tokens,
                        breakers.circuitBreaker("catalog"), bulkheads.bulkhead("catalog"))
                : new FixtureShowPricing(fixture, clock);
    }
}
```

`application.yml`:

```yaml
catalog:
  base-url: ${CATALOG_BASE_URL:http://catalog:8080}
  connect-timeout: 500ms
  read-timeout: 3s
```

and under `resilience4j.circuitbreaker.instances` add `catalog` with the values of `payment` (`record-exceptions: java.io.IOException`, `java.util.concurrent.TimeoutException`, `java.util.concurrent.ExecutionException`), and `bulkhead.instances.catalog: {max-concurrent-calls: 20, max-wait-duration: 0}`. In Compose add `CATALOG_BASE_URL: http://catalog:8080` to `booking` and remove "the pricing fixture is the classpath default" from its comment.

- [ ] **Step 4: Tests.** In `FixtureShowPricingTest` delete `theBundledFixtureLoads`. Run `mvn -B -pl services/booking -am verify`. A test that relied on the classpath default now gets 503: give it a temporary fixture file, as `CreateBookingIT` does. Expected: PASS.

- [ ] **Step 5: Commit** `feat(booking): price from Catalog; the fixture stays for tests only`.

---

### Task 7: Smoke checks on real shows, and documentation

**Files:**
- Modify: `tools/lib.sh`, `tools/checks/booking.sh`, `tools/checks/notification.sh`, `docs/project-rules.md`, `docs/deferred-scope.md`, `docs/rfcs/0002-booking-and-payment-saga.md`, `README.md`, `loadtest/README.md`

**Interfaces:**
- Consumes: `/v1/shows`, `make seed`.
- Produces: `catalog_show` (in `tools/lib.sh`): prints the id of a seeded, non-hot show in Bengaluru (a city with no hot screen) that Seat already knows.

- [ ] **Step 1: Helper.** In `tools/lib.sh`:

```bash
# catalog_show: a Bengaluru show (no hot screen there) starting tomorrow or later, once Seat knows it
catalog_show() {
  local id i
  for i in $(seq 1 60); do
    id="$(curl -fsS -m 10 "$CATALOG_URL/v1/shows?city=Bengaluru&size=50" 2>/dev/null | js '
      const soon = Date.now() + 24 * 3600 * 1000;
      const s = JSON.parse(require("fs").readFileSync(0,"utf8")).items
        .find(x => !x.hot && Date.parse(x.startsAt) > soon);
      process.stdout.write(s ? s.showId : "");')" || id=""
    if [ -n "$id" ] && [ "$(sql_as "$POSTGRES_USER" "$POSTGRES_PASSWORD" \
        "SELECT count(*) FROM seat.show_state WHERE show_id = '$id'")" = 1 ]; then
      printf '%s' "$id"; return 0
    fi
    sleep 1
  done
  return 1
}
```

- [ ] **Step 2: Checks.** In `booking.sh` and `notification.sh` replace `SHOW=show-demo-1`, its comment and the `seat-cli seed-show` condition: `SHOW="$(catalog_show)"` then `if [ -n "$SHOW" ]; then`, with the failure text `"no seeded catalog show (run make seed)"`. The `ok` text becomes "a catalog show is known to Seat". `release_show_rows` stays. The `seat`, `waiting-room`, `audit` checks, the e2e tests and the load test keep `seat-cli seed-show`: they test Seat or use the fixture mode.

- [ ] **Step 3: Verify the whole chain.** `make reset && make up-ledger && make smoke && make smoke-ledger`; then `make test-int`, `make test-e2e`, `make lint`. Expected: all pass; `booking` reaches `AWAITING_PAYMENT` on a catalog show priced by Catalog. If `make test-int` leaves Seat without shows (its tests truncate Seat tables), run `make seed`. Record what was run.

- [ ] **Step 4: Documentation.**
  - `docs/project-rules.md`: section 2 add a "Catalog (built)" paragraph (tables, the hourly tick, TMDB and fallback, public `PublicRead` routes, pricing endpoint for `seatflow-booking`, insert-only shows), replace the `FixtureShowPricing` sentence in the Booking paragraph, mention `PublicRead` under `libs/platform`; section 6 `tools/seed.sh`; section 7 the `catalog` service in `core`, port 8098, `TMDB_API_KEY`, `CATALOG_BASE_URL`, `make seed` (and take `seed` out of the "added by later sub-projects" sentence); section 14 nine images in `scan-images`.
  - `docs/deferred-scope.md`, new section:

```markdown
## Cut from sub-project 5 (catalog)

Decided by the owner on 2026-12-13.

| # | Cut | What we do instead | To bring it back later |
|---|---|---|---|
| 16 | Admin screens and APIs to create or edit venues, screens and shows | `seed-plan.json` and the hourly seeder | Admin APIs with the admin console (sub-project 7) |
| 17 | Editing or cancelling a show on sale (see also 6) | Shows are insert-only, `show_version` stays 1, Catalog never publishes `ShowCancelled` | As in row 6 |
| 18 | A separate search read model or search engine | Queries over the Catalog tables, full-text on the title only | A read table or OpenSearch if search gets slow |
| 19 | Closing a show in Seat at the booking cutoff | Booking refuses it (`SHOW_CHANGED`); Seat still accepts a hold, which expires | Publish `CLOSED` with a new version at the cutoff |
| 20 | Removing past shows and old TMDB rows | They stay; `make reset` clears them. TMDB allows caching for six months | A purge job |
| 21 | Hosting posters | The browser loads them from TMDB's image host | Download and serve them |
| 22 | Caching browse answers for when search is down | None | A short-lived cache in the gateway or the site |
| 23 | Show name, venue and time in the mails | Unchanged mails | Notification reads them from Catalog |
```

  - RFC 0002 section 4.2: append one sentence: "Sub-project 5: the endpoint exists; the fixture is used only when `BOOKING_PRICING_FIXTURE` names a file; Catalog unreachable is `503 PRICING_UNAVAILABLE`."
  - `README.md`: a short "Movie data" paragraph with the TMDB attribution sentence, how to set `TMDB_API_KEY`, and that without it the movies are made up. The website (sub-project 6) must show the sentence and the TMDB logo.
  - `loadtest/README.md`: note that the load test still seeds Seat with `seat-cli` and prices from `pricing-loadtest.json`.

- [ ] **Step 5: Commit** `test,docs(catalog): smoke checks use catalog shows; document sub-project 5`. After pushing is allowed, check every CI job, `scan` and `scan-images (catalog)` included.

---

## Coverage check

| Requirement | Task |
|---|---|
| Movies, venues, screens, shows, seat layouts | 1, 2, 3 |
| Pricing endpoint replacing the fixture | 5, 6 |
| Search by title, city, date, genre, language, price | 4 |
| Seat setup driven by `catalog.events` | 3 (existing Seat consumer), 7 |
| Seed script for venues, screens, shows | 3 (`seed-plan.json`, seeder, `make seed`) |
| TMDB import, local cache, attribution, scheduled refresh, fallback | 2, 4, 7 |
| CI: go, java, scan-images, compose-smoke, Trivy coverage | 1 (step 9), 7 |

## Open questions for the owner

1. **Anonymous browsing.** The platform requires a token on every route. Task 4 adds `PublicRead` (anonymous `GET`/`HEAD`, `/v1/` paths only). Recommendation: yes; the data is public and BookMyShow browses without login. If no, drop `PublicRead` and the beans.
2. **TMDB credential.** Recommendation: put the "API Read Access Token" in `TMDB_API_KEY`, not the short v3 key, which TMDB takes as a URL parameter and would reach traces.
3. **Seed inside the service.** The "seed script" is a data file plus an hourly seeder, with `make seed` to force it, so the demo always has a week of shows. Recommendation: accept; a one-off script would leave the demo empty after seven days.
4. **Catalogue size.** Three cities, six screens, four slots, seven days (about 170 shows), one hot show a day (500 seats, Mumbai 18:00). Recommendation: keep.
5. **Which TMDB list.** "Now playing", region `IN`, at most 20, English metadata. Recommendation: keep.
6. **Fixture mode in Booking.** Kept for the e2e and load tests behind `BOOKING_PRICING_FIXTURE`. Recommendation: keep; moving those runs to Catalog shows is work with no product value.

## Owner decisions (2026-12-13)

The owner accepted the recommended option for all six open questions: anonymous GET/HEAD browsing on `/v1/`; `TMDB_API_KEY` holds the API Read Access Token, sent as a header; seeding runs inside the service (hourly seeder, `make seed`); catalogue of 3 cities, 6 screens, about 170 shows with one 500-seat hot show a day; up to 20 "now playing" movies, region IN, English; Booking keeps its fixture mode for e2e and load tests.
