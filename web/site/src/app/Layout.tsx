import { motion, useReducedMotion, useScroll, useTransform } from "motion/react";
import { Suspense, use, useRef, useState } from "react";
import { Link, Outlet, ScrollRestoration } from "react-router";
import { ThemeSwitch } from "../components/ThemeSwitch";
import { catalog } from "../data/catalog";
import "./Layout.css";

const LINKS = ["Browse", "My bookings"];

function Attribution() {
  const { attribution } = use(catalog());
  return attribution ? <p>{attribution}</p> : null;
}

function Footer() {
  const ref = useRef<HTMLElement>(null);
  const reduce = useReducedMotion();
  const { scrollYProgress } = useScroll({ target: ref, offset: ["start end", "end end"] });
  const stretch = useTransform(scrollYProgress, [0, 1], ["75%", "100%"]);
  return (
    <footer ref={ref} className="footer">
      <motion.p className="footer-word" style={{ fontStretch: reduce ? "100%" : stretch }} aria-hidden="true">
        SeatFlow
      </motion.p>
      <Suspense fallback={null}><Attribution /></Suspense>
    </footer>
  );
}

export function Layout() {
  const [over, setOver] = useState<string | null>(null);
  return (
    <>
      <header className="nav">
        <Link to="/" viewTransition className="wordmark">
          <span className="mark" aria-hidden="true"><i /><i /><i /></span>
          SeatFlow
        </Link>
        <nav onPointerLeave={() => setOver(null)}>
          {LINKS.map((name) => (
            <span key={name} className="navlink" onPointerEnter={() => setOver(name)}>
              {over === name && (
                <motion.span layoutId="navpill" className="navpill"
                  transition={{ type: "spring", stiffness: 420, damping: 30 }} />
              )}
              {name === "Browse"
                ? <Link to="/" viewTransition>{name}</Link>
                : <button type="button" title="Not part of this prototype">{name}</button>}
            </span>
          ))}
        </nav>
        <ThemeSwitch />
        <button type="button" className="button small" title="Not part of this prototype">Sign in</button>
      </header>
      <Suspense fallback={<div className="loading" role="status" aria-label="Loading"><i /><i /><i /></div>}>
        <Outlet />
        <Footer />
      </Suspense>
      <ScrollRestoration />
    </>
  );
}
