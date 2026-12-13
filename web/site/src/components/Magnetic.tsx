import { motion, useMotionValue, useReducedMotion, useSpring } from "motion/react";
import type { PointerEvent, ReactNode } from "react";

/** Leans toward the pointer: a hint that this is the thing to press. */
export function Magnetic({ children }: { children: ReactNode }) {
  const reduce = useReducedMotion();
  const spring = { stiffness: 260, damping: 16, mass: 0.4 };
  const x = useSpring(useMotionValue(0), spring);
  const y = useSpring(useMotionValue(0), spring);
  const pull = (e: PointerEvent<HTMLElement>) => {
    if (reduce) return;
    const box = e.currentTarget.getBoundingClientRect();
    x.set((e.clientX - box.left - box.width / 2) * 0.24);
    y.set((e.clientY - box.top - box.height / 2) * 0.34);
  };
  return (
    <motion.span style={{ x, y, display: "inline-block" }} onPointerMove={pull}
      onPointerLeave={() => { x.set(0); y.set(0); }}>
      {children}
    </motion.span>
  );
}
