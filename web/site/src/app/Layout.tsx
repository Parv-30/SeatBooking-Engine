import { motion, useReducedMotion, useScroll, useTransform } from "motion/react";
import { useRef, useState } from "react";
import { Link, Outlet, ScrollRestoration } from "react-router";
import { ThemeSwitch } from "../components/ThemeSwitch";
import { useAuth } from "../auth/auth";
import { reload, useAttribution, useSampleMode } from "../data/store";
import "./Layout.css";

const LINKS = ["Browse", "My bookings"];

function Account() {
  const { user, ready, problem, signIn, register, signOut } = useAuth();
  if (!ready) return <div className="account" />;
  return (
    <div className="account">
      {user ? (
        <>
          <span className="who" title={user.email}>{user.name}</span>
          <button type="button" className="button quiet small" onClick={signOut}>Sign out</button>
        </>
      ) : (
        <>
          <button type="button" className="button quiet small" onClick={register}>Create account</button>
          <button type="button" className="button small" onClick={() => signIn()}>Sign in</button>
        </>
      )}
      {problem && <p className="account-problem" role="alert">{problem}</p>}
    </div>
  );
}

function Footer() {
  const ref = useRef<HTMLElement>(null);
  const reduce = useReducedMotion();
  const attribution = useAttribution();
  const { scrollYProgress } = useScroll({ target: ref, offset: ["start end", "end end"] });
  const stretch = useTransform(scrollYProgress, [0, 1], ["75%", "100%"]);
  return (
    <footer ref={ref} className="footer">
      <motion.p className="footer-word" style={{ fontStretch: reduce ? "100%" : stretch }} aria-hidden="true">
        SeatFlow
      </motion.p>
      {attribution && <p>{attribution}</p>}
    </footer>
  );
}

export function Layout() {
  const [over, setOver] = useState<string | null>(null);
  const sample = useSampleMode();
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
                ? <Link to="/movies" viewTransition>{name}</Link>
                : <button type="button" title="Coming soon">{name}</button>}
            </span>
          ))}
        </nav>
        {sample && (
          <button type="button" className="sample" onClick={reload}
            title="The box office is not answering, so these are sample films. Select to try again.">
            Sample listings
          </button>
        )}
        <ThemeSwitch />
        <Account />
      </header>
      <Outlet />
      <Footer />
      <ScrollRestoration />
    </>
  );
}
