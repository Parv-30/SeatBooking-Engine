import {
  AnimatePresence, motion, type MotionValue, useMotionValue, useReducedMotion, useScroll, useSpring, useTransform,
} from "motion/react";
import { type CSSProperties, type FocusEvent, type PointerEvent, useEffect, useLayoutEffect, useRef, useState } from "react";
import { Link } from "react-router";
import type { Movie } from "../api/types";
import { Magnetic } from "../components/Magnetic";
import { Marquee } from "../components/Marquee";
import { Pills } from "../components/Pills";
import { Poster } from "../components/Poster";
import { SplitText } from "../components/SplitText";
import { Failed, Notice } from "../components/State";
import { TimeBlock } from "../components/TimeBlock";
import { cityList, movieList, showList } from "../data/catalog";
import { fairDay } from "../data/listing";
import { prime, useCredit, useLoad } from "../data/store";
import { languageName, relativeDay, timeOfDay } from "../lib/format";
import { formatPaise } from "../lib/money";
import { usePalette, usePosterSrc } from "../lib/usePoster";
import "./HomePage.css";

const movieLink = (movie: Movie) => `/movies/${movie.movieId}`;

const facts = (movie: Movie) => [
  movie.genres.slice(0, 2).join(", "),
  movie.runtimeMinutes ? `${movie.runtimeMinutes} min` : null,
  languageName(movie.language),
].filter(Boolean).join(". ");

/** The width of a line in ems, measured in the face and width it will be set in. */
function ems(line: string): number {
  const ctx = document.createElement("canvas").getContext("2d")!;
  ctx.fontStretch = "condensed";
  ctx.font = "800 100px 'Bricolage Grotesque Variable', system-ui";
  return ctx.measureText(line).width / 100;
}

/** At most two lines, as even as the words allow. */
function twoLines(title: string): string[] {
  const words = title.split(" ");
  if (words.length === 1) return words;
  const splits = words.slice(1).map((_, i) => [words.slice(0, i + 1).join(" "), words.slice(i + 1).join(" ")]);
  const widest = (lines: string[]) => Math.max(...lines.map((l) => l.length));
  return splits.reduce((best, next) => (widest(next) < widest(best) ? next : best));
}

function Shape({ name, depth, x, y, scroll }: {
  name: string; depth: number; x: MotionValue<number>; y: MotionValue<number>; scroll: MotionValue<number>;
}) {
  const reduce = useReducedMotion();
  const tx = useTransform(() => x.get() * depth);
  const ty = useTransform(() => y.get() * depth - scroll.get() * depth * 0.05);
  return (
    <motion.span className={`shape shape-${name}`} aria-hidden="true" style={reduce ? undefined : { x: tx, y: ty }}>
      <i />
    </motion.span>
  );
}

function Hero({ movies, intro }: { movies: Movie[]; intro: boolean }) {
  const [feature, ...others] = movies;
  const sides = others.slice(0, 2);
  const [looking, setLooking] = useState(0);
  const lit = [feature, ...sides][looking] ?? feature;
  const [litSrc] = usePosterSrc(lit);
  const palette = usePalette(litSrc);
  const reduce = useReducedMotion();
  const { scrollY } = useScroll();
  const drift = useTransform(scrollY, [0, 600], [0, -60]);
  const sideDrift = useTransform(scrollY, [0, 600], [0, -130]);
  const spring = { stiffness: 60, damping: 16 };
  const x = useSpring(useMotionValue(0), spring);
  const y = useSpring(useMotionValue(0), spring);
  const times = useLoad(`shows:next:${feature.movieId}`,
    () => showList(new URLSearchParams({ movieId: feature.movieId, size: "1" })));
  const next = times.data?.items[0];
  const lines = twoLines(feature.title);
  const widest = Math.max(2.6, ...lines.map(ems));

  const follow = (e: PointerEvent) => {
    x.set((e.clientX / innerWidth - 0.5) * 24);
    y.set((e.clientY / innerHeight - 0.5) * 18);
  };

  return (
    <section className="hero" data-intro={intro || undefined} data-look={looking} onPointerMove={follow}
      style={{ "--room-a": palette.a, "--room-b": palette.b, "--ems": widest } as CSSProperties}>
      <div className="hero-stage">
        <Shape name="block" depth={-0.7} x={x} y={y} scroll={scrollY} />
        <Shape name="disc" depth={1.6} x={x} y={y} scroll={scrollY} />
        <Shape name="leaf" depth={-1.8} x={x} y={y} scroll={scrollY} />
        <Shape name="arch" depth={0.8} x={x} y={y} scroll={scrollY} />
        <Shape name="bean" depth={2.4} x={x} y={y} scroll={scrollY} />

        <motion.div className="feature" style={{ y: reduce ? 0 : drift }} onPointerEnter={() => setLooking(0)}>
          <div className="feature-in">
            <Poster movie={feature} to={movieLink(feature)} slot="feature" eager />
          </div>
        </motion.div>

        {sides.map((movie, i) => (
          <motion.div key={movie.movieId} className={`side side-${i + 1}`} style={{ y: reduce || i === 0 ? 0 : sideDrift }}
            onPointerEnter={() => setLooking(i + 1)} onPointerLeave={() => setLooking(0)}
            onFocus={() => setLooking(i + 1)} onBlur={() => setLooking(0)}>
            <div className="side-in">
              <Poster movie={movie} to={movieLink(movie)} slot="side" eager />
            </div>
          </motion.div>
        ))}

        <div className="hero-copy">
          <h1 className="hero-title">
            {lines.map((line, i) => (
              <span className="slab" key={i}><SplitText text={line} delay={180 + i * 180} step={38} /></span>
            ))}
          </h1>
          <div className="hero-detail">
            <p className="hero-facts">{facts(feature)}</p>
            <p className="hero-overview">{feature.overview}</p>
            <div className="hero-action">
              <Magnetic>
                <Link className="button" to={movieLink(feature)} viewTransition>Pick seats</Link>
              </Magnetic>
              {next && (
                <span>{relativeDay(next.startsAt, next.venueTz)}, {timeOfDay(next.startsAt, next.venueTz)}</span>
              )}
            </div>
          </div>
        </div>
      </div>
    </section>
  );
}

function ReelCard({ movie, index, intro }: { movie: Movie; index: number; intro: boolean }) {
  const reduce = useReducedMotion();
  const [src] = usePosterSrc(movie);
  const palette = usePalette(src);
  return (
    <motion.figure className="card" data-shape={index % 4} initial={reduce || !intro ? false : "out"} whileInView="in"
      viewport={{ once: true, amount: 0.15 }}
      style={{ "--poster-a": palette.a, "--poster-b": palette.b } as CSSProperties}>
      <motion.span className="card-back" aria-hidden="true"
        variants={{ out: { opacity: 0 }, in: { opacity: 1, transition: { delay: 0.55 } } }} />
      <motion.div className="card-art" variants={{
        out: { clipPath: "inset(45% 30% 45% 30% round 180px)", rotate: index % 2 ? 8 : -8 },
        in: { clipPath: "inset(-20% -20% -20% -20% round 0px)", rotate: 0 },
      }} transition={{ duration: 0.9, ease: [0.2, 0.9, 0.2, 1] }}>
        <Poster movie={movie} to={movieLink(movie)} slot="reel" />
      </motion.div>
      <figcaption>
        <strong>{movie.title}</strong>
        <span>{facts(movie)}</span>
      </figcaption>
    </motion.figure>
  );
}

function Reel({ movies, intro }: { movies: Movie[]; intro: boolean }) {
  const section = useRef<HTMLElement>(null);
  const track = useRef<HTMLDivElement>(null);
  const reduce = useReducedMotion();
  const [overflow, setOverflow] = useState(0);
  const { scrollYProgress } = useScroll({ target: section, offset: ["start 75%", "end 35%"] });
  const scrolled = useTransform(() => 40 - scrollYProgress.get() * (overflow + 40));
  const nudge = useSpring(useMotionValue(0), { stiffness: 200, damping: 30 });
  const x = useTransform(() => scrolled.get() + nudge.get());
  const stretch = useTransform(scrollYProgress, [0, 0.45], ["75%", "100%"]);

  // measured before paint, so a poster shrinking back lands where it will stay
  useLayoutEffect(() => {
    const node = track.current!;
    const measure = () => setOverflow(Math.max(0, node.scrollWidth - document.documentElement.clientWidth));
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(node);
    observer.observe(document.documentElement);
    return () => observer.disconnect();
  }, []);

  // keyboard focus must never land off screen
  const reveal = (e: FocusEvent) => {
    if (reduce || !e.target.matches(":focus-visible")) return;
    const box = e.target.getBoundingClientRect();
    const shift = box.left < 40 ? 40 - box.left : box.right > innerWidth - 40 ? innerWidth - 40 - box.right : 0;
    nudge.set(nudge.get() + shift);
  };

  return (
    <section ref={section} className="reel" onFocus={reveal} onBlur={() => nudge.set(0)}>
      <motion.h2 style={{ fontStretch: reduce ? "90%" : stretch }}>Now showing</motion.h2>
      <motion.div ref={track} className="track" style={{ x: reduce ? 0 : x }}>
        {movies.map((movie, i) => <ReelCard key={movie.movieId} movie={movie} index={i} intro={intro} />)}
      </motion.div>
    </section>
  );
}

function Board({ intro }: { intro: boolean }) {
  const cities = useLoad("cities", cityList);
  const [chosen, setCity] = useState<string | null>(null);
  const city = chosen ?? cities.data?.[0];
  const list = useLoad(`shows:board:${city}`,
    () => showList(new URLSearchParams(city ? { city, size: "50" } : { size: "50" })), { keepPrevious: true });
  // the first day that still has a fair choice of times
  const shows = fairDay(list.data?.items ?? [], 6);
  const screens = [...new Set(shows.map((s) => `${s.venueName}|${s.screenName}`))].sort();

  return (
    <section className="board">
      <div className="board-head">
        <h2>Pick a time</h2>
        {cities.data && city && (
          <Pills label="City" id="citypill" value={city} onChange={setCity}
            options={cities.data.map((name) => ({ value: name, label: name }))} />
        )}
      </div>
      {list.error ? <Failed what="Showtimes" onRetry={list.retry} />
        : !list.data ? <div className="board-wait" role="status" aria-label="Loading showtimes"><i className="skel" /><i className="skel" /></div>
        : shows.length === 0 ? <Notice title="No shows yet">Nothing is on sale here. Try another city.</Notice>
        : (
          <AnimatePresence mode="wait" initial={false}>
            <motion.div key={shows[0].city} initial={{ opacity: 0 }} animate={{ opacity: 1 }} exit={{ opacity: 0 }}
              transition={{ duration: 0.16 }}>
              {screens.map((screen, row) => {
                const [venue, name] = screen.split("|");
                return (
                  <div className="board-row" key={screen}>
                    <h3>
                      {venue}
                      <span>{name}, {relativeDay(shows[0].startsAt, shows[0].venueTz).toLowerCase()}</span>
                    </h3>
                    <ul>
                      {shows.filter((s) => s.venueName === venue && s.screenName === name).slice(0, 5).map((show, i) => (
                        <TimeBlock key={show.showId} show={show} label={show.movieTitle} order={row * 3 + i} intro={intro}
                          note={show.hot ? "High demand" : `From ${formatPaise(show.minPricePaise)}`} />
                      ))}
                    </ul>
                  </div>
                );
              })}
            </motion.div>
          </AnimatePresence>
        )}
    </section>
  );
}

/** The home page's own shapes, still grey, while the films load. */
function Skeleton() {
  return (
    <div className="hero hero-wait" role="status" aria-label="Loading films">
      <div className="hero-stage">
        <i className="skel feature" /><i className="skel side side-1" /><i className="skel side side-2" />
        <div className="hero-copy"><i className="skel" /><i className="skel" /><i className="skel" /></div>
      </div>
    </div>
  );
}

/* Entrances play on the first visit only. Coming back, everything is already in place for the poster to land on. */
let introPlayed = false;

function Films({ movies }: { movies: Movie[] }) {
  const [intro] = useState(() => !introPlayed);
  useEffect(() => { introPlayed = true; }, []);
  // the band and the reel move by their own length: more films would only move them faster
  const front = movies.slice(0, 8);
  return (
    <>
      <Hero movies={movies} intro={intro} />
      <Marquee items={front.map((m) => m.title)} />
      <Reel movies={front} intro={intro} />
      <Board intro={intro} />
    </>
  );
}

export function HomePage() {
  const { data, sample, error, retry } = useLoad("movies:home", () => movieList(new URLSearchParams({ size: "20" })));
  useCredit(data?.attribution);
  // each film's own page can then show it at once
  data?.items.forEach((movie) => prime(`movie:${movie.movieId}`, { movie, attribution: data.attribution }, sample));
  return (
    <main className="home">
      {error ? <div className="notice-page"><Failed what="The films" onRetry={retry} /></div>
        : !data ? <Skeleton />
        : data.items.length === 0 ? <div className="notice-page"><Notice title="No films showing">Nothing is on sale right now. Check back soon.</Notice></div>
        : <Films movies={data.items} />}
    </main>
  );
}
