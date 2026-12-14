import { motion } from "motion/react";
import type { CSSProperties, PointerEvent } from "react";
import { Link } from "react-router";
import type { Show } from "../api/types";
import { timeOfDay } from "../lib/format";
import { usePalette, usePosterSrc } from "../lib/usePoster";
import "./TimeBlock.css";

interface Props {
  show: Show;
  /** The line under the time: the film on the home board, the screen on the film's page. */
  label: string;
  note: string;
  order: number;
  intro: boolean;
}

/** One showtime, in its film's colour. The film's poster opens from the pointer. */
export function TimeBlock({ show, label, note, order, intro }: Props) {
  const [src] = usePosterSrc({ title: show.movieTitle, posterUrl: show.posterUrl });
  const palette = usePalette(src);
  const point = (e: PointerEvent<HTMLElement>) => {
    const box = e.currentTarget.getBoundingClientRect();
    e.currentTarget.style.setProperty("--mx", `${e.clientX - box.left}px`);
    e.currentTarget.style.setProperty("--my", `${e.clientY - box.top}px`);
  };
  return (
    <motion.li initial={intro ? { opacity: 0, y: 36, rotate: order % 2 ? 4 : -4 } : false} whileInView={{ opacity: 1, y: 0, rotate: 0 }}
      viewport={{ once: true }} transition={{ type: "spring", stiffness: 180, damping: 18, delay: (order % 6) * 0.05 }}>
      <Link to={`/shows/${show.showId}${show.hot ? "/queue" : ""}`} viewTransition className="time" data-shape={order % 3}
        data-hot={show.hot || undefined} onPointerEnter={point} onPointerMove={point}
        style={{ "--fill": order % 2 ? palette.b : palette.a } as CSSProperties}>
        {/* an <img>, not a CSS background: TMDB's cached copy of a no-CORS load is refused to the CORS ones after it */}
        <span className="time-art" aria-hidden="true"><img src={src} alt="" crossOrigin="anonymous" /></span>
        <span className="time-clock num">{timeOfDay(show.startsAt, show.venueTz)}</span>
        <span className="time-film">{label}</span>
        <span className="time-price num">{note}</span>
      </Link>
    </motion.li>
  );
}
