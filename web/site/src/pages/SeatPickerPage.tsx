import { AnimatePresence, motion } from "motion/react";
import { type CSSProperties, useCallback, useEffect, useMemo, useReducer, useRef, useState } from "react";
import { Link, Navigate, useNavigate, useParams } from "react-router";
import { createBooking } from "../api/bookings";
import { ApiError } from "../api/http";
import { holdSeats, releaseHold, renewHold } from "../api/seats";
import type { SeatState, ShowDetail, Tier } from "../api/types";
import { RequireAuth, useAuth } from "../auth/auth";
import { Countdown } from "../components/Countdown";
import { Magnetic } from "../components/Magnetic";
import { RollingNumber } from "../components/RollingNumber";
import { SeatMap } from "../components/SeatMap";
import { SplitText } from "../components/SplitText";
import { Failed, Notice } from "../components/State";
import { showById, showList } from "../data/catalog";
import { useCredit, useLoad } from "../data/store";
import { createFailure } from "../lib/checkout";
import { burst, flyTo } from "../lib/effects";
import { longDay, relativeDay, timeOfDay } from "../lib/format";
import {
  askingHold, type Attempt, attemptFor, bookedHold, clearAdmission, clearHold, holdFailure, loadAdmission, loadHold, saveHold,
  type StoredHold, unaskedHold,
} from "../lib/holding";
import { formatPaise } from "../lib/money";
import { groupRows } from "../lib/seats";
import { useLiveSeats } from "../lib/useLiveSeats";
import { usePalette, usePosterSrc } from "../lib/usePoster";
import { emptyRoom, lostSeats, roomReducer } from "./room";
import "./SeatPickerPage.css";

const TIER_NAMES: Record<Tier, string> = { PREMIUM: "Premium", GOLD: "Gold", SILVER: "Silver" };
const HOLD_MS = 5 * 60_000;
const BUSY = "The box office is busy. Try again in a moment.";

const failureOf = (cause: unknown) => {
  if (cause instanceof ApiError) return cause;
  console.error(cause);
  return new ApiError(-1, "BUG", {});
};

interface Props {
  detail: ShowDetail;
  /** Whose hold this is; empty for a sample film, which has no box office. */
  owner: string;
  sample: boolean;
  /** Fetch the show again. */
  refresh(): void;
}

function Picker({ detail, owner, sample, refresh }: Props) {
  const { show, prices, seats } = detail;
  const { showId } = show;
  const { token, signIn } = useAuth();
  const navigate = useNavigate();
  const [src, onError] = usePosterSrc({ title: show.movieTitle, posterUrl: show.posterUrl });
  const palette = usePalette(src);
  const rows = useMemo(() => groupRows(seats), [seats]);
  const [room, dispatch] = useReducer(roomReducer, null, () => emptyRoom(sample ? null : loadHold(showId, owner)));
  const [closed, setClosed] = useState(false);
  const attempt = useRef<Attempt | null>(null);
  const list = useRef<HTMLUListElement>(null);
  const holdButton = useRef<HTMLButtonElement>(null);

  const mine = useMemo(() => new Set([...(room.hold?.seatIds ?? []), ...room.pending]), [room.hold, room.pending]);
  const feed = useLiveSeats(showId, { enabled: !sample, token, mine });
  const { map, reload } = feed;
  const states = useMemo(
    () => new Map<string, SeatState>([...(map?.seats ?? [])].map(([id, seat]) => [id, seat.state])), [map]);

  // noticed while rendering, so a seat that was taken is never shown as yours
  const lost = lostSeats(room, states);
  if (lost.length) dispatch({ type: "taken", seatIds: lost });

  useEffect(() => {
    if (!room.note) return;
    const timer = setTimeout(() => dispatch({ type: "hush", id: room.note!.id }), 7000);
    return () => clearTimeout(timer);
  }, [room.note]);

  const chosen = room.selected.map((id) => seats.find((s) => s.seatId === id)).filter((s) => s !== undefined);
  const selected = useMemo(() => new Set(room.selected), [room.selected]);
  const total = chosen.reduce((sum, seat) => sum + prices[seat.tier], 0);
  const held = room.hold !== null;
  const others = useLoad(`shows:film:${show.movieId}`,
    () => showList(new URLSearchParams({ movieId: show.movieId, size: "50" })));
  const times = (others.data?.items ?? []).filter((s) => s.showId !== showId).slice(0, 3);
  const choices = [show, ...times].sort((a, b) => Date.parse(a.startsAt) - Date.parse(b.startsAt));

  const toggle = (seatId: string) => {
    const adding = !selected.has(seatId) && !held && !room.busy && selected.size < 6;
    const node = document.querySelector<HTMLElement>(`[data-seat="${seatId}"]`);
    if (adding && node && list.current) flyTo(node, list.current);
    dispatch({ type: "toggle", seatId });
  };

  const forget = useCallback((text?: string) => {
    clearHold(showId);
    attempt.current = null;
    dispatch({ type: "gone", text });
    reload();
  }, [showId, reload]);

  const hold = async () => {
    if (!map) return;
    const bearer = await token();
    if (!bearer) return signIn();
    const seatIds = [...room.selected];
    attempt.current = attemptFor(attempt.current, seatIds, map.showVersion);
    dispatch({ type: "asking", seatIds });
    try {
      const admission = show.hot ? loadAdmission(showId, owner) ?? undefined : undefined;
      const answer = await holdSeats(showId, { seatIds, showVersion: map.showVersion },
        { token: bearer, key: attempt.current.key, admission });
      // a hold that was released must not be replayed by the next one
      attempt.current = null;
      const stored: StoredHold = { ...answer, owner, showVersion: map.showVersion };
      saveHold(showId, stored);
      if (holdButton.current) burst(holdButton.current);
      dispatch({ type: "held", hold: stored });
    } catch (cause) {
      const failure = holdFailure(failureOf(cause));
      if (failure.settled) attempt.current = null;
      if (failure.then === "queue") {
        clearAdmission(showId);
        void navigate(`/shows/${showId}/queue`, { viewTransition: true });
      }
      const named = failure.then === "taken" && failure.seats.length > 0;
      dispatch({ type: "failed", text: named ? "" : failure.text, settled: failure.settled });
      if (named) dispatch({ type: "taken", seatIds: failure.seats });
      if (failure.then === "closed") setClosed(true);
      // a closed show may be a cancelled one: the fresh detail says so
      if (failure.then === "refetch" || failure.then === "closed") refresh();
      if (failure.then === "refetch" || failure.then === "taken") reload();
    }
  };

  const extend = async () => {
    const current = room.hold!;
    const bearer = await token();
    if (!bearer) return signIn();
    dispatch({ type: "working" });
    const keep = (next: StoredHold) => {
      saveHold(showId, next);
      dispatch({ type: "extended", hold: next });
    };
    try {
      const { expiresAt } = await renewHold(showId, current.holdId, bearer);
      keep({ ...current, expiresAt, extended: true });
    } catch (cause) {
      const { code } = failureOf(cause);
      if (code === "HOLD_LOST" || code === "HOLD_NOT_FOUND") return forget("Your hold is gone. Choose your seats again.");
      if (code === "RENEW_LIMIT") keep({ ...current, extended: true });
      dispatch({
        type: "say",
        text: code === "RENEW_LIMIT" ? "A hold can be extended once, and this one was."
          : code === "HOLD_NOT_RENEWABLE" ? "These seats are already going to payment." : BUSY,
      });
    }
  };

  const release = async () => {
    const bearer = await token();
    if (!bearer) return signIn();
    dispatch({ type: "working" });
    try {
      await releaseHold(showId, room.hold!.holdId, bearer);
      forget();
    } catch (cause) {
      if (failureOf(cause).code === "HOLD_NOT_FOUND") return forget();
      dispatch({ type: "say", text: BUSY });
    }
  };

  /* The booking's key comes from the hold, so pressing again after silence or a reload cannot book twice. */
  const proceed = async () => {
    const current = room.hold!;
    const bearer = await token();
    if (!bearer) return signIn();
    const version = current.showVersion ?? show.showVersion;
    const asking = askingHold({ ...current, showVersion: version });
    saveHold(showId, asking);
    dispatch({ type: "working" });
    try {
      const booking = await createBooking(bearer, showId, version, current);
      saveHold(showId, bookedHold(asking, booking.bookingId, booking.reservedUntil));
      void navigate(`/checkout/${booking.bookingId}`, { viewTransition: true });
    } catch (cause) {
      const error = failureOf(cause);
      if (error.status === 401) return signIn();
      const failure = createFailure(error);
      const next = failure.settled ? unaskedHold(asking) : asking;
      saveHold(showId, next);
      dispatch({ type: "extended", hold: next });
      dispatch({ type: "say", text: failure.text });
      if (failure.then === "refetch") {
        refresh();
        reload();
      }
    }
  };

  const expired = useCallback(() => forget("Your hold ran out. Choose your seats again."), [forget]);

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
              {show.venueName}, {show.screenName}, {show.city}. {longDay(show.startsAt, show.venueTz)} at {timeOfDay(show.startsAt, show.venueTz)}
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
          {map || sample ? (
            <SeatMap rows={rows} states={states} selected={selected} changed={feed.changed} prices={prices} onToggle={toggle} />
          ) : feed.error ? <Failed what="The seat map" onRetry={reload} /> : (
            <div role="status" aria-label="Loading seats"><i className="skel wait-screen" /><i className="skel wait-seats" /></div>
          )}
          <ul className="legend">
            <li><i data-key="PREMIUM" />Premium</li>
            <li><i data-key="GOLD" />Gold</li>
            <li><i data-key="SILVER" />Silver</li>
            <li><i data-key="SELECTED" />Yours</li>
            <li><i data-key="HELD" />Held by someone</li>
            <li><i data-key="CONFIRMED" />Sold</li>
          </ul>
          <p className="fineprint" role="status">
            {sample ? "Sample film: these seats cannot be held."
              : map && !feed.live ? "Live updates are reconnecting. The map may be a few seconds behind." : ""}
          </p>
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
                  <button type="button" disabled={held || room.busy} onClick={() => toggle(seat.seatId)}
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
          {room.hold?.bookingId ? (
            <div className="next">
              <Link to={`/checkout/${room.hold.bookingId}`} viewTransition className="button">Finish payment</Link>
              <p>Your seats are reserved while you pay.</p>
            </div>
          ) : room.hold ? (
            <>
              {!room.hold.asked && (
                <Countdown until={Date.parse(room.hold.expiresAt)} total={HOLD_MS} label="Held for you" onDone={expired} />
              )}
              <div className="next">
                <button type="button" className="button" disabled={room.busy} onClick={proceed}>
                  {room.busy ? "One moment" : "Continue to payment"}
                </button>
                {room.hold.asked && !room.busy && <p>Press again to see your booking. It will not book twice.</p>}
              </div>
              {!room.hold.asked && (
                <div className="pair">
                  {!room.hold.extended && (
                    <button type="button" className="button quiet small" disabled={room.busy} onClick={extend}>Extend hold</button>
                  )}
                  <button type="button" className="button quiet small" disabled={room.busy} onClick={release}>Release seats</button>
                </div>
              )}
            </>
          ) : (
            <Magnetic>
              <button ref={holdButton} type="button" className="button" onClick={hold}
                disabled={chosen.length === 0 || room.busy || closed || !map}>
                {room.busy ? "Holding seats" : "Hold seats"}
              </button>
            </Magnetic>
          )}
        </aside>
      </div>
    </main>
  );
}

/** A hot show is entered through the waiting room; everything else goes straight in. */
function Door(props: Omit<Props, "owner" | "sample"> & { showId: string }) {
  const { user } = useAuth();
  const { show } = props.detail;
  const owner = user!.id;
  // only for the show in the address: the previous one stays up while the next loads
  const [turnedAway] = useState(() => show.hot && show.showId === props.showId
    && !loadHold(show.showId, owner) && !loadAdmission(show.showId, owner));
  if (turnedAway) return <Navigate to={`/shows/${show.showId}/queue`} replace />;
  return <Picker {...props} owner={owner} sample={false} />;
}

export function SeatPickerPage() {
  const { showId = "" } = useParams();
  const { data, sample, error, retry } = useLoad(`show:${showId}`, () => showById(showId), { keepPrevious: true });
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
  if (data.cancelled) {
    return (
      <main className="notice-page">
        <Notice title="This show was cancelled"
          action={<Link to={`/movies/${data.show.movieId}`} viewTransition className="button">Other showtimes</Link>}>
          Anyone who booked it gets the full amount back.
        </Notice>
      </main>
    );
  }
  // samples exist only under the dev server
  if (import.meta.env.DEV && sample) {
    return <Picker key={data.show.showId} detail={data} owner="" sample refresh={retry} />;
  }
  return (
    <RequireAuth>
      <Door key={data.show.showId} detail={data} showId={showId} refresh={retry} />
    </RequireAuth>
  );
}
