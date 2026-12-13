import {
  motion, useAnimationFrame, useMotionValue, useReducedMotion, useScroll, useSpring, useTransform, useVelocity,
} from "motion/react";
import { useRef } from "react";
import "./Marquee.css";

/** The one moving band: it drifts, speeds up and turns with your scrolling, and stops under the pointer. */
export function Marquee({ items }: { items: string[] }) {
  const reduce = useReducedMotion();
  const paused = useRef(false);
  const heading = useRef(-1);
  const { scrollY } = useScroll();
  const velocity = useSpring(useVelocity(scrollY), { damping: 40, stiffness: 300 });
  const base = useMotionValue(0);
  // two identical halves, so wrapping at -50% is invisible
  const x = useTransform(base, (v) => `${(((v % 50) - 50) % 50)}%`);

  useAnimationFrame((_, delta) => {
    if (reduce || paused.current) return;
    const speed = velocity.get();
    if (Math.abs(speed) > 40) heading.current = speed > 0 ? -1 : 1;
    base.set(base.get() + heading.current * (delta / 1000) * (1.1 + Math.min(Math.abs(speed) / 190, 9)));
  });

  return (
    <div className="marquee" aria-hidden="true"
      onPointerEnter={() => { paused.current = true; }} onPointerLeave={() => { paused.current = false; }}>
      <motion.div className="marquee-track" style={{ x: reduce ? 0 : x }}>
        {[0, 1].map((half) => (
          <div className="marquee-half" key={half}>
            {[...items, ...(items.length < 6 ? items : [])].map((item, i) => (
              <span className="marquee-item" key={i}>
                {item}
                <i className="marquee-shape" data-shape={i % 4} />
              </span>
            ))}
          </div>
        ))}
      </motion.div>
    </div>
  );
}
