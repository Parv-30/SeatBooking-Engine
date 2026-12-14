import { motion } from "motion/react";
import { useState } from "react";
import { Link, Outlet, ScrollRestoration } from "react-router";
import "../../src/app/Layout.css";
import { ThemeSwitch } from "../../src/components/ThemeSwitch";
import { RequireAdmin, useAuth } from "./auth";

const LINKS = [{ name: "Search", to: "/" }, { name: "Refunds", to: "/refunds" }, { name: "Policy", to: "/policy" }, { name: "Shows", to: "/shows" }];

export function Layout() {
  const [over, setOver] = useState<string | null>(null);
  const { user, signOut } = useAuth();
  return (
    <>
      <header className="nav">
        <Link to="/" viewTransition className="wordmark">
          <span className="mark" aria-hidden="true"><i /><i /><i /></span>
          SeatFlow admin
        </Link>
        <nav onPointerLeave={() => setOver(null)}>
          {LINKS.map(({ name, to }) => (
            <span key={name} className="navlink" onPointerEnter={() => setOver(name)}>
              {over === name && (
                <motion.span layoutId="navpill" className="navpill" transition={{ type: "spring", stiffness: 420, damping: 30 }} />
              )}
              <Link to={to} viewTransition>{name}</Link>
            </span>
          ))}
        </nav>
        <ThemeSwitch />
        <div className="account">
          {user && (
            <>
              <span className="who">{user.name}</span>
              <button type="button" className="button quiet small" onClick={signOut}>Sign out</button>
            </>
          )}
        </div>
      </header>
      <RequireAdmin><Outlet /></RequireAdmin>
      <ScrollRestoration />
    </>
  );
}
