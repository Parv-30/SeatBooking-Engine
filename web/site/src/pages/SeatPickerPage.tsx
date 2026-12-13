import { AnimatePresence, motion } from "motion/react";
import { type CSSProperties, useEffect, useMemo, useReducer, useRef, useState } from "react";
import { Link, useParams } from "react-router";
import type { ShowDetail, Tier } from "../api/types";
import { Magnetic } from "../components/Magnetic";
import { RollingNumber } from "../components/RollingNumber";
import { SeatMap } from "../components/SeatMap";
import { SplitText } from "../components/SplitText";
import { Failed, Notice } from "../components/State";
import { showById, showList } from "../data/catalog";
import { useCredit, useLoad } from "../data/store";
import { burst, flyTo } from "../lib/effects";
import { dayName, relativeDay, timeOfDay } from "../lib/format";
import { formatPaise } from "../lib/money";
import { groupRows } from "../lib/seats";
import { usePalette, usePosterSrc } from "../lib/usePoster";
import { initialRoom, roomReducer } from "./room";
import "./SeatPickerPage.css";

const TIER_NAMES: Record<Tier, string> = { PREMIUM: "Premium", GOLD: "Gold", SILVER: "Silver" };
const HOLD_MS = 5 * 60_000;

function Countdown({ until, onDone }: { until: number; onDone(): void }) {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 250);
    return () => clearInterval(timer);
  }, []);
  const left = Math.max(0, until - now);
  useEffect(() => { if (left === 0) onDone(); }, [left, onDone]);
  const seconds = Math.ceil(left / 1000);
  return (
    <div className="countdown" style={{ "--left": Math.min(1, left / HOLD_MS) } as CSSProperties}>
      <span className="ring" aria-hidden="true" />
      <RollingNumber text={`${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}`} />
      <span className="countdown-label">Held for you</span>
    </div>
  );
}

function Picker({ detail }: { detail: ShowDetail }) {
  const { show, prices, seats } = detail;
  const [src, onError] = usePosterSrc({ title: show.movieTitle, posterUrl: show.posterUrl });
  const palette = usePalette(src);
  const rows = useMemo(() => groupRows(seats), [seats]);
  const [room, dispatch] = useReducer(roomReducer, detail, initialRoom);
  const list = useRef<HTMLUListElement>(null);
  const holdButton = useRef<HTMLButtonElement>(null);

  // the prototype's stand-in for the live seat feed
  useEffect(() => {
    const timer = setInterval(() => {
      if (!document.hidden) dispatch({ type: "others", dice: Array.from({ length: 8 }, () => Math.random()) });
    }, 2000);
    return () => clearInterval(timer);
  }, []);

  useEffect(() => {
    if (!room.note) return;
    const timer = setTimeout(() => dispatch({ type: "hush", id: room.note!.id }), 4500);
    return () => clearTimeout(timer);
  }, [room.note]);

  const chosen = room.selected.map((id) => seats.find((s) => s.seatId === id)!);
  const selected = useMemo(() => new Set(room.selected), [room.selected]);
  const total = chosen.reduce((sum, seat) => sum + prices[seat.tier], 0);
  const held = room.heldUntil !== null;
  const others = useLoad(`shows:film:${show.movieId}`,
    () => showList(new URLSearchParams({ movieId: show.movieId, size: "50" })));
  const times = (others.data?.items ?? []).filter((s) => s.showId !== show.showId).slice(0, 3);
  const choices = [show, ...times].sort((a, b) => Date.parse(a.startsAt) - Date.parse(b.startsAt));

  const toggle = (seatId: string) => {
    const adding = !selected.has(seatId) && !held && selected.size < 6;
    const node = document.querySelector<HTMLElement>(`[data-seat="${seatId}"]`);
    if (adding && node && list.current) flyTo(node, list.current);
    dispatch({ type: "toggle", seatId });
  };

  const hold = () => {
    if (holdButton.current) burst(holdButton.current);
    dispatch({ type: "hold", until: Date.now() + HOLD_MS });
  };
  const expire = useMemo(() => () => dispatch({ type: "expired" }), []);

  return (
    <main className="picker" style={{ "--poster-a": palette.a, "--poster-b": palette.b } as CSSProperties}>
      <header className="stage">
        <div className="stage-field" aria-hidden="true"><i /><i /><i /><i /></div>
        <div className="stage-inner">
          <img className="stage-poster" src={src} alt="" crossOrigin="anonymous" onError={onError}
            style={{ viewTransitionName: "poster" }} />
          <div className="stage-copy">
            <Link to={`/movies/${show.movieId}`} viewTransition className="back">All showtimes</Link>
            <h1><SplitText text={show.movieTitle} delay={160} step={24} /></h1>
            <p>
              {show.venueName}, {show.screenName}, {show.city}. {relativeDay(show.startsAt, show.venueTz)},{" "}
              {dayName(show.startsAt, show.venueTz)} at {timeOfDay(show.startsAt, show.venueTz)}
              {show.hot && <strong className="hot">High demand</strong>}
            </p>
            <nav className="times" aria-label="Other times for this film">
              {choices.map((option) => (
                <Link key={option.showId} to={`/shows/${option.showId}`} viewTransition replace
                  aria-current={option.showId === show.showId ? "true" : undefined}>
                  <span className="num">{timeOfDay(option.startsAt, option.venueTz)}</span>
                  <small>{relativeDay(option.startsAt, option.venueTz)}, {option.venueName}</small>
                </Link>
              ))}
            </nav>
          </div>
        </div>
      </header>

      <div className="room">
        <div className="floor">
          <SeatMap rows={rows} states={room.states} selected={selected} changed={room.changed} prices={prices} onToggle={toggle} />
          <ul className="legend">
            <li><i data-key="PREMIUM" />Premium</li>
            <li><i data-key="GOLD" />Gold</li>
            <li><i data-key="SILVER" />Silver</li>
            <li><i data-key="SELECTED" />Yours</li>
            <li><i data-key="HELD" />Held by someone</li>
            <li><i data-key="CONFIRMED" />Sold</li>
          </ul>
          <p className="fineprint">Prototype: other people's picks are simulated.</p>
        </div>

        <aside className="rail" data-held={held || undefined}>
          <h2>Your seats</h2>
          <div aria-live="polite">
            <AnimatePresence>
              {room.note && (
                <motion.p key={room.note.id} className="note" initial={{ opacity: 0, y: -12, rotate: -3 }}
                  animate={{ opacity: 1, y: 0, rotate: 0, x: [0, -9, 8, -5, 3, 0] }} exit={{ opacity: 0, scale: 0.9 }}
                  transition={{ duration: 0.45 }}>
                  {room.note.text}
                </motion.p>
              )}
            </AnimatePresence>
          </div>
          <ul className="stubs" ref={list}>
            <AnimatePresence mode="popLayout">
              {chosen.map((seat) => (
                <motion.li layout key={seat.seatId} data-tier={seat.tier}
                  initial={{ opacity: 0, x: -40, rotate: -6 }} animate={{ opacity: 1, x: 0, rotate: 0 }}
                  exit={{ opacity: 0, x: 60, rotate: 8 }} transition={{ type: "spring", stiffness: 460, damping: 30 }}>
                  <button type="button" disabled={held} onClick={() => toggle(seat.seatId)}
                    aria-label={`${held ? "Held" : "Remove"} seat ${seat.seatId}, ${TIER_NAMES[seat.tier]}, ${formatPaise(prices[seat.tier])}`}>
                    <b className="num">{seat.seatId}</b>
                    <span>{TIER_NAMES[seat.tier]}<em className="num">{formatPaise(prices[seat.tier])}</em></span>
                    {!held && <small aria-hidden="true">Remove</small>}
                  </button>
                </motion.li>
              ))}
            </AnimatePresence>
          </ul>
          {chosen.length === 0 && (
            <div className="empty">
              <span aria-hidden="true"><i /><i /><i /></span>
              <p>Choose up to 6 seats on the map.</p>
            </div>
          )}
          <p className="total">
            <span>Total</span>
            <RollingNumber text={formatPaise(total)} />
          </p>
          {held ? (
            <>
              <Countdown until={room.heldUntil!} onDone={expire} />
              <button type="button" className="button quiet" onClick={() => dispatch({ type: "release" })}>Release seats</button>
            </>
          ) : (
            <Magnetic>
              <button ref={holdButton} type="button" className="button" disabled={chosen.length === 0} onClick={hold}>
                Hold seats
              </button>
            </Magnetic>
          )}
        </aside>
      </div>
    </main>
  );
}

export function SeatPickerPage() {
  const { showId = "" } = useParams();
  const { data, error, retry } = useLoad(`show:${showId}`, () => showById(showId), { keepPrevious: true });
  useCredit(data?.attribution);

  if (error) {
    return (
      <main className="notice-page">
        {error.status === 404 ? (
          <Notice title="That show is not on sale"
            action={<Link to="/movies" viewTransition className="button">All films</Link>}>
            It may have started already.
          </Notice>
        ) : <Failed what="This show" onRetry={retry} />}
      </main>
    );
  }
  if (!data) {
    return (
      <main className="picker-wait" role="status" aria-label="Loading seats">
        <i className="skel wait-stage" />
        <div className="room"><div className="floor"><i className="skel wait-screen" /><i className="skel wait-seats" /></div><i className="skel wait-rail" /></div>
      </main>
    );
  }
  return <Picker key={data.show.showId} detail={data} />;
}
