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
