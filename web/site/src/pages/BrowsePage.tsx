import { AnimatePresence, motion } from "motion/react";
import { type CSSProperties, useEffect, useEffectEvent, useState } from "react";
import { Link, useSearchParams } from "react-router";
import type { Movie } from "../api/types";
import { Pills } from "../components/Pills";
import { Poster } from "../components/Poster";
import { Failed, Notice } from "../components/State";
import { cityList, movieWall } from "../data/catalog";
import { browseParams, facetsOf, FILTERS, HOME_ZONE, nextDates } from "../data/listing";
import { prime, useCredit, useLoad } from "../data/store";
import { languageName } from "../lib/format";
import { usePalette, usePosterSrc } from "../lib/usePoster";
import "./BrowsePage.css";

/* How far each filtered wall was opened, so that coming back finds it as it was. */
const opened = new Map<string, number>();
/* The wall's entrance plays once; later cells just move to their new places. */
let seen = false;

const weekday = (date: string) =>
  new Intl.DateTimeFormat("en-IN", { timeZone: HOME_ZONE, weekday: "short", day: "numeric" })
    .format(new Date(`${date}T12:00:00+05:30`));

const facts = (movie: Movie) => [
  movie.genres.slice(0, 2).join(", "), movie.runtimeMinutes ? `${movie.runtimeMinutes} min` : null,
  languageName(movie.language),
].filter(Boolean).join(". ");

function Cell({ movie, wide, order }: { movie: Movie; wide: boolean; order: number }) {
  const [src] = usePosterSrc(movie);
  const palette = usePalette(src);
  const to = `/movies/${movie.movieId}`;
  return (
    <motion.li layout="position" className="cell" data-wide={wide || undefined}
      initial={seen ? { opacity: 0 } : { opacity: 0, y: 48, rotate: order % 2 ? 4 : -4 }}
      animate={{ opacity: 1, y: 0, rotate: 0 }} exit={{ opacity: 0, scale: 0.85 }}
      transition={{ type: "spring", stiffness: 190, damping: 20, delay: seen ? 0 : (order % 12) * 0.045 }}
      style={{ "--poster-a": palette.a, "--poster-b": palette.b } as CSSProperties}>
      <Poster movie={movie} to={to} slot="wall" eager={order < 12} />
      <div className="cell-copy">
        <Link to={to} viewTransition tabIndex={-1}>{movie.title}</Link>
        <span>{facts(movie)}</span>
        {wide && <p>{movie.overview}</p>}
      </div>
    </motion.li>
  );
}

function Toggles({ label, values, chosen, name, onChoose }: {
  label: string; values: string[]; chosen: string; name(value: string): string; onChoose(value: string): void;
}) {
  return (
    <div className="toggles" role="group" aria-label={label}>
      {values.map((value) => (
        <button key={value} type="button" aria-pressed={value === chosen}
          onClick={() => onChoose(value === chosen ? "" : value)}>{name(value)}</button>
      ))}
    </div>
  );
}

export function BrowsePage() {
  const [url, setUrl] = useSearchParams();
  const value = (name: string) => url.get(name) ?? "";
  const set = (name: string, next: string) => setUrl((now) => {
    const after = new URLSearchParams(now);
    if (next) after.set(name, next);
    else after.delete(name);
    return after;
  }, { replace: true, preventScrollReset: true });

  // typing waits a moment before it becomes a query
  const q = value("q");
  const [typed, setTyped] = useState(q);
  const [applied, setApplied] = useState(q);
  if (q !== applied) {
    setApplied(q);
    if (q !== typed.trim()) setTyped(q);
  }
  const search = useEffectEvent(() => set("q", typed.trim()));
  useEffect(() => {
    if (typed.trim() === q) return;
    const timer = setTimeout(() => search(), 280);
    return () => clearTimeout(timer);
  }, [typed, q]);

  const filter = browseParams(url, 0).toString();
  const [, setMore] = useState(0);
  const pages = opened.get(filter) ?? 1;
  const films = useLoad(`browse:${filter}:${pages}`, () => movieWall((page) => browseParams(url, page), pages),
    { keepPrevious: true });
  const cities = useLoad("cities", cityList);
  useCredit(films.data?.attribution);
  const items = films.data?.items ?? [];
  items.forEach((movie) => prime(`movie:${movie.movieId}`, { movie, attribution: films.data!.attribution }, films.sample));
  useEffect(() => { if (films.data) seen = true; }, [films.data]);

  const { genres, languages } = facetsOf(items, url.get("genre"), url.get("language"));
  const filtered = FILTERS.some((name) => url.has(name));
  const clear = () => { setTyped(""); setUrl({}, { replace: true }); };

  return (
    <main className="browse">
      <h1 className="sr-only">Browse films</h1>
      <div className="search">
        <input type="search" value={typed} maxLength={100} placeholder="Search films" aria-label="Search films"
          onChange={(e) => setTyped(e.target.value)} />
        {filtered && <button type="button" className="button quiet small" onClick={clear}>Clear all</button>}
        <span className="search-line" aria-hidden="true" />
      </div>

      <div className="filters">
        {cities.data && (
          <Pills label="City" id="browse-city" value={value("city")} onChange={(next) => set("city", next)}
            options={[{ value: "", label: "All cities" }, ...cities.data.map((name) => ({ value: name, label: name }))]} />
        )}
        <Pills label="Date" id="browse-date" value={value("date")} onChange={(next) => set("date", next)}
          options={[{ value: "", label: "Any day" },
            ...nextDates(7).map((date, i) => ({ value: date, label: i === 0 ? "Today" : weekday(date) }))]} />
        <Toggles label="Genre" values={genres} chosen={value("genre")} name={(g) => g} onChoose={(g) => set("genre", g)} />
        <Toggles label="Language" values={languages} chosen={value("language")} name={languageName}
          onChoose={(l) => set("language", l)} />
      </div>

      {films.error ? <Failed what="The films" onRetry={films.retry} />
        : !films.data ? (
          <ul className="wall" role="status" aria-label="Loading films">
            {Array.from({ length: 10 }, (_, i) => (
              <li className="cell" data-wide={i % 4 === 3 || undefined} key={i}><i className="skel" /></li>
            ))}
          </ul>
        ) : items.length === 0 ? (
          <Notice title="No film matches"
            action={filtered && <button type="button" className="button" onClick={clear}>Clear all</button>}>
            {filtered ? "Try a shorter title, another day or fewer filters." : "Nothing is on sale right now. Check back soon."}
          </Notice>
        ) : (
          <>
            <ul className="wall" data-stale={films.stale || undefined}>
              <AnimatePresence mode="popLayout">
                {items.map((movie, i) => <Cell key={movie.movieId} movie={movie} wide={i % 4 === 3} order={i} />)}
              </AnimatePresence>
            </ul>
            {films.data.hasMore && !films.stale && (
              <p className="more">
                <button type="button" className="button quiet" onClick={() => { opened.set(filter, pages + 1); setMore((n) => n + 1); }}>
                  Show more
                </button>
              </p>
            )}
          </>
        )}
    </main>
  );
}
