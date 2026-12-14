import { motion, useReducedMotion } from "motion/react";
import { type CSSProperties, useEffect } from "react";
import { Link, useParams, useSearchParams } from "react-router";
import type { Movie } from "../api/types";
import { Pills } from "../components/Pills";
import { SplitText } from "../components/SplitText";
import { Failed, Notice } from "../components/State";
import { TimeBlock } from "../components/TimeBlock";
import { cityList, movieById, showList } from "../data/catalog";
import { byVenue, HOME_ZONE, nextDates } from "../data/listing";
import { useCredit, useLoad } from "../data/store";
import { languageName } from "../lib/format";
import { formatPaise } from "../lib/money";
import { usePalette, usePosterSrc } from "../lib/usePoster";
import "./MoviePage.css";

const part = (date: string, options: Intl.DateTimeFormatOptions) =>
  new Intl.DateTimeFormat("en-IN", { timeZone: HOME_ZONE, ...options }).format(new Date(`${date}T12:00:00+05:30`));

function DateTabs({ dates, value, onChange }: { dates: string[]; value: string; onChange(date: string): void }) {
  return (
    <div className="dates" role="group" aria-label="Date">
      {dates.map((date, i) => (
        <button key={date} type="button" aria-pressed={date === value} onClick={() => onChange(date)}>
          {date === value && (
            <motion.span layoutId="datepill" className="date-ink" transition={{ type: "spring", stiffness: 380, damping: 28 }} />
          )}
          <span>{i === 0 ? "Today" : part(date, { weekday: "short" })}</span>
          <b className="num">{part(date, { day: "numeric" })}</b>
          <span>{part(date, { month: "short" })}</span>
        </button>
      ))}
    </div>
  );
}

function Showtimes({ movie }: { movie: Movie }) {
  const [url, setUrl] = useSearchParams();
  const dates = nextDates(7);
  const date = dates.includes(url.get("date") ?? "") ? url.get("date")! : dates[0];
  const city = url.get("city") ?? "";
  const cities = useLoad("cities", cityList);
  const params = new URLSearchParams({ movieId: movie.movieId, date, size: "50" });
  if (city) params.set("city", city);
  const list = useLoad(`shows:${params}`, () => showList(params), { keepPrevious: true });
  useCredit(list.data?.attribution);
  const rows = byVenue(list.data?.items ?? []);
  const set = (name: string, value: string) => setUrl((now) => {
    const next = new URLSearchParams(now);
    if (value) next.set(name, value);
    else next.delete(name);
    return next;
  }, { replace: true, preventScrollReset: true });

  return (
    <section className="showtimes">
      <div className="showtimes-head">
        <h2>Showtimes</h2>
        {cities.data && (
          <Pills label="City" id="movie-city" value={city} onChange={(value) => set("city", value)}
            options={[{ value: "", label: "All cities" }, ...cities.data.map((name) => ({ value: name, label: name }))]} />
        )}
      </div>
      <DateTabs dates={dates} value={date} onChange={(value) => set("date", value)} />
      {list.error ? <Failed what="Showtimes" onRetry={list.retry} />
        : !list.data ? (
          <div className="venues-wait" role="status" aria-label="Loading showtimes">
            {[0, 1].map((row) => (
              <div className="venue" key={row}><i className="skel venue-name" /><div>{[0, 1, 2, 3].map((i) => <i className="skel" key={i} />)}</div></div>
            ))}
          </div>
        ) : rows.length === 0 ? (
          <Notice title="No shows on this day"
            action={date !== dates[6] && (
              <button type="button" className="button" onClick={() => set("date", dates[dates.indexOf(date) + 1])}>
                Show the next day
              </button>
            )}>
            Try another date{city ? " or another city" : ""}.
          </Notice>
        ) : (
          <div className="venues" data-stale={list.stale || undefined}>
            {rows.map((row, r) => (
              <div className="venue" key={row.venueId}>
                <h3>{row.venueName}<span>{row.city}</span></h3>
                <ul>
                  {row.shows.map((show, i) => (
                    <TimeBlock key={show.showId} show={show} label={show.screenName} order={r * 3 + i} intro
                      note={show.hot ? "Queue" : `From ${formatPaise(show.minPricePaise)}`} />
                  ))}
                </ul>
              </div>
            ))}
          </div>
        )}
    </section>
  );
}

function Film({ movie }: { movie: Movie }) {
  const [src, onError] = usePosterSrc(movie);
  const palette = usePalette(src);
  const reduce = useReducedMotion();
  const year = movie.releaseDate?.slice(0, 4);
  const facts = [
    ...movie.genres, movie.runtimeMinutes ? `${movie.runtimeMinutes} min` : null, languageName(movie.language), year,
  ].filter(Boolean) as string[];

  return (
    <div className="film" style={{ "--poster-a": palette.a, "--poster-b": palette.b } as CSSProperties}>
      <header className="film-stage">
        <div className="film-field" aria-hidden="true"><i /><i /><i /><i /><i /></div>
        <div className="film-inner">
          <img className="film-poster" src={src} alt={movie.title} crossOrigin="anonymous" onError={onError}
            style={{ viewTransitionName: "poster" }} />
          <div className="film-copy">
            <Link to="/movies" viewTransition className="back">All films</Link>
            <h1 data-long={movie.title.length > 28 || undefined}><SplitText text={movie.title} delay={160} step={22} /></h1>
            <ul className="facts">
              {facts.map((fact, i) => (
                <motion.li key={fact} initial={reduce ? false : { opacity: 0, y: 14 }} animate={{ opacity: 1, y: 0 }}
                  transition={{ delay: 0.35 + i * 0.06 }}>{fact}</motion.li>
              ))}
            </ul>
            <p>{movie.overview}</p>
          </div>
        </div>
      </header>
      <Showtimes movie={movie} />
    </div>
  );
}

export function MoviePage() {
  const { movieId = "" } = useParams();
  const { data, error, retry } = useLoad(`movie:${movieId}`, () => movieById(movieId));
  useCredit(data?.attribution);
  useEffect(() => {
    if (data) document.title = `${data.movie.title} - SeatFlow`;
    return () => { document.title = "SeatFlow"; };
  }, [data]);

  if (error) {
    return (
      <main className="notice-page">
        {error.status === 404 ? (
          <Notice title="That film is not listed"
            action={<Link to="/movies" viewTransition className="button">All films</Link>}>
            It may have stopped showing.
          </Notice>
        ) : <Failed what="This film" onRetry={retry} />}
      </main>
    );
  }
  return (
    <main>
      {data ? <Film key={data.movie.movieId} movie={data.movie} /> : (
        <div className="film" role="status" aria-label="Loading film">
          <header className="film-stage">
            <div className="film-inner">
              <i className="skel film-poster" />
              <div className="film-copy"><i className="skel wait-title" /><i className="skel wait-line" /><i className="skel wait-line" /></div>
            </div>
          </header>
        </div>
      )}
    </main>
  );
}
