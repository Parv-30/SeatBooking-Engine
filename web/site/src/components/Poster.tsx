import { motion, useMotionValue, useReducedMotion, useSpring } from "motion/react";
import { type PointerEvent, useState } from "react";
import { Link, useViewTransitionState } from "react-router";
import type { Movie } from "../api/types";
import { usePosterSrc } from "../lib/usePoster";
import "./Poster.css";

/* The poster that was last clicked keeps the shared transition name, so it shrinks back into place. */
let lastSource = "";

interface Props {
  movie: Movie;
  to: string;
  /** Tells apart two posters of one film on the same page. */
  slot?: string;
  eager?: boolean;
}

export function Poster({ movie, to, slot = "poster", eager = false }: Props) {
  const source = `${slot}:${movie.movieId}`;
  const moving = useViewTransitionState(to);
  const [clicked, setClicked] = useState(() => lastSource === source);
  const [src, onError] = usePosterSrc(movie);
  const reduce = useReducedMotion();
  const spring = { stiffness: 220, damping: 18 };
  const rotateX = useSpring(useMotionValue(0), spring);
  const rotateY = useSpring(useMotionValue(0), spring);

  const tilt = (e: PointerEvent<HTMLElement>) => {
    if (reduce) return;
    const box = e.currentTarget.getBoundingClientRect();
    const x = (e.clientX - box.left) / box.width;
    const y = (e.clientY - box.top) / box.height;
    rotateX.set((0.5 - y) * 12);
    rotateY.set((x - 0.5) * 14);
    e.currentTarget.style.setProperty("--sheen-x", `${x * 100}%`);
    e.currentTarget.style.setProperty("--sheen-y", `${y * 100}%`);
  };
  const rest = () => { rotateX.set(0); rotateY.set(0); };

  return (
    <Link to={to} viewTransition className="poster" onPointerMove={tilt} onPointerLeave={rest}
      onClick={() => { lastSource = source; setClicked(true); }}>
      <motion.span className="poster-face" style={{ rotateX, rotateY, transformPerspective: 900 }}>
        <img src={src} alt={movie.title} crossOrigin="anonymous" onError={onError}
          loading={eager ? "eager" : "lazy"}
          style={{ viewTransitionName: moving && clicked && lastSource === source ? "poster" : "none" }} />
      </motion.span>
    </Link>
  );
}
