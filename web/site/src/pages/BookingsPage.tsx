/*
 * My bookings: what still needs finishing, upcoming shows as stubs on a timeline, and everything else as rows. A cancel
 * shows the server's quote and sends exactly that refund.
 */
import { motion } from "motion/react";
import { type CSSProperties, useState } from "react";
import { Link } from "react-router";
import { type Booking, cancel, quote } from "../api/bookings";
import { ApiError } from "../api/http";
import type { ShowDetail } from "../api/types";
import { RequireAuth, useAuth } from "../auth/auth";
import { Failed, Notice } from "../components/State";
import { useCredit, useShows } from "../data/store";
import { cancelFlow, type CancelView } from "../lib/cancelFlow";
import { dayName, timeOfDay } from "../lib/format";
import { groupBookings, statusWords } from "../lib/history";
import { formatPaise } from "../lib/money";
import { phaseOf } from "../lib/phase";
import { cancelBlocked } from "../lib/reasons";
import { useBookings } from "../lib/useBookings";
import { usePalette, usePosterSrc } from "../lib/usePoster";
import "./BookingsPage.css";

function toneOf(booking: Booking): string | undefined {
  if (booking.refund) {
    if (booking.refund.status === "SETTLED") return "done";
    return booking.refund.status === "FAILED_ESCALATED" ? "wrong" : "moving";
  }
  const phase = phaseOf(booking);
  if (phase === "pay" || phase === "failed") return "wrong";
  return phase === "reserving" || phase === "processing" || phase === "refunding" ? "moving" : undefined;
}

/** The film's name, poster and venue for one booking; plain words until Catalog answers. */
function useLook(booking: Booking, detail: ShowDetail | undefined) {
  const show = detail?.show;
  const zone = show?.venueTz ?? "Asia/Kolkata";
  const [src, onError] = usePosterSrc({ title: show?.movieTitle ?? "SeatFlow", posterUrl: show?.posterUrl ?? null });
  return {
    src, onError, zone,
    title: show?.movieTitle ?? "Your booking",
    place: show ? `${show.venueName}, ${show.screenName}, ${show.city}` : "",
    when: `${dayName(booking.showStartsAt, zone)} at ${timeOfDay(booking.showStartsAt, zone)}`,
  };
}

interface Actions {
  onCancelled(booking: Booking): void;
  onStale(): void;
}

function CancelPanel({ view, onConfirm, onClose, onRetry }: {
  view: CancelView; onConfirm(): void; onClose(): void; onRetry(): void;
}) {
  if (view.step === "closed") return view.note ? <p className="cancel-note" role="status">{view.note}</p> : null;
  return (
    <motion.div className="cancel-panel" initial={{ opacity: 0, y: -12 }} animate={{ opacity: 1, y: 0 }}
      role="group" aria-label="Cancel this booking">
      {view.step === "asking" && <p role="status">Working out your refund.</p>}
      {view.step === "failed" && (
        <>
          <p role="alert">{view.text}</p>
          <div className="cancel-actions">
            <button type="button" className="button small" onClick={onRetry}>Try again</button>
            <button type="button" className="button quiet small" onClick={onClose}>Keep booking</button>
          </div>
        </>
      )}
      {view.step === "quoted" && (
        <>
          {view.note && <p className="cancel-note" role="alert">{view.note}</p>}
          {view.quote.cancellable ? (
            <dl>
              <div><dt>Refund share</dt><dd className="num">{view.quote.percent}%</dd></div>
              <div className="cancel-refund">
                <dt>Back to your card</dt><dd className="num">{formatPaise(view.quote.refundPaise)}</dd>
              </div>
              <div><dt>Cancellation fee</dt><dd className="num">{formatPaise(view.quote.feePaise)}</dd></div>
            </dl>
          ) : <p>{cancelBlocked(view.quote)}</p>}
          <div className="cancel-actions">
            {view.quote.cancellable && (
              <button type="button" className="button small" disabled={view.busy} onClick={onConfirm}>
                {view.busy ? "Cancelling" : "Confirm cancel"}
              </button>
            )}
            <button type="button" className="button quiet small" disabled={view.busy} onClick={onClose}>Keep booking</button>
          </div>
        </>
      )}
    </motion.div>
  );
}

function Upcoming({ booking, detail, onCancelled, onStale }: { booking: Booking; detail?: ShowDetail } & Actions) {
  const { token, signIn } = useAuth();
  const [view, setView] = useState<CancelView>({ step: "closed", note: "" });
  const look = useLook(booking, detail);
  const palette = usePalette(look.src);
  // everything handed over here stays the same for the life of the stub
  const [flow] = useState(() => {
    const bearer = async () => {
      const value = await token();
      if (!value) throw new ApiError(401, "UNAUTHORIZED", {});
      return value;
    };
    return cancelFlow({
      quote: async () => quote(await bearer(), booking.bookingId),
      cancel: async (expected) => cancel(await bearer(), booking.bookingId, expected),
      done: onCancelled, stale: onStale, signIn: () => signIn(), emit: setView,
    });
  });
  const part = (options: Intl.DateTimeFormatOptions) =>
    new Intl.DateTimeFormat("en-IN", { timeZone: look.zone, ...options }).format(new Date(booking.showStartsAt));

  return (
    <motion.li layout="position" className="upcoming" data-booking={booking.bookingId}
      style={{ "--poster-a": palette.a, "--poster-b": palette.b } as CSSProperties}>
      <p className="upcoming-date" aria-hidden="true"><b className="num">{part({ day: "numeric" })}</b>{part({ month: "short" })}</p>
      <article className="stub">
        <img src={look.src} alt="" crossOrigin="anonymous" onError={look.onError} />
        <div className="stub-copy">
          <h3>{look.title}</h3>
          <p>{look.when}</p>
          <p className="stub-place">{look.place}</p>
          <p className="stub-seats">
            {booking.seats.map((s) => <b key={s.seatId} className="num" data-tier={s.tier}>{s.seatId}</b>)}
            <strong className="num">{formatPaise(booking.amountPaise)}</strong>
          </p>
        </div>
        <div className="stub-actions">
          <Link to={`/bookings/${booking.bookingId}`} viewTransition className="button small">
            {booking.seats.length > 1 ? "View tickets" : "View ticket"}
          </Link>
          {view.step === "closed" && (
            <button type="button" className="button quiet small" onClick={() => void flow.open()}>Cancel booking</button>
          )}
        </div>
      </article>
      <CancelPanel view={view} onConfirm={() => void flow.confirm()} onClose={() => flow.close()}
        onRetry={() => void flow.open()} />
    </motion.li>
  );
}

function Row({ booking, detail }: { booking: Booking; detail?: ShowDetail }) {
  const look = useLook(booking, detail);
  const phase = phaseOf(booking);
  const open = !booking.showCancelled && (phase === "pay" || phase === "reserving" || phase === "processing");
  return (
    <motion.li layout="position" className="row" data-booking={booking.bookingId}>
      <img src={look.src} alt="" crossOrigin="anonymous" onError={look.onError} />
      <div>
        <h3>{look.title}</h3>
        <p>{look.when}</p>
      </div>
      <p className="row-seats num">{booking.seats.map((s) => s.seatId).join(", ")}</p>
      <p className="row-amount num">{formatPaise(booking.amountPaise)}</p>
      <p><span className="status" data-tone={toneOf(booking)}>{open && phase === "pay" ? "Not paid yet" : statusWords(booking)}</span></p>
      {open ? (
        <Link to={`/checkout/${booking.bookingId}`} viewTransition
          className={phase === "pay" ? "button small" : "button quiet small"}>
          {phase === "pay" ? "Finish payment" : "See progress"}
        </Link>
      ) : (
        <Link to={`/bookings/${booking.bookingId}`} viewTransition className="row-more"
          aria-label={`Details of ${look.title}, ${look.when}`}>
          Details
        </Link>
      )}
    </motion.li>
  );
}

function Bookings() {
  const { bookings, error, shaky, set, check } = useBookings();
  const [said, setSaid] = useState("");
  const shows = useShows(bookings?.map((b) => b.showId) ?? []);
  useCredit([...shows.values()].find((s) => s.attribution)?.attribution);
  const [onCancelled] = useState(() => (booking: Booking) => {
    set(booking);
    setSaid("Booking cancelled. Its refund is shown below.");
  });

  if (!bookings) {
    return (
      <main className="bookings">
        {error && error.status !== 401 ? <Failed what="Your bookings" onRetry={check} /> : (
          <div className="loading" role="status" aria-label="Loading your bookings"><i /><i /><i /></div>
        )}
        {shaky && <p className="bookings-note" role="status">The box office is not answering. Asking again.</p>}
      </main>
    );
  }
  const { unfinished, upcoming, past } = groupBookings(bookings);
  const rows = (list: Booking[]) => (
    <ul className="rows">
      {list.map((b) => <Row key={b.bookingId} booking={b} detail={shows.get(b.showId)} />)}
    </ul>
  );

  return (
    <main className="bookings">
      <h1>My bookings</h1>
      {shaky && <p className="bookings-note" role="status">The box office missed a beat. Asking again.</p>}
      <p className="bookings-said" role="status">{said}</p>
      {bookings.length === 0 && (
        <Notice title="No bookings yet" action={<Link to="/movies" viewTransition className="button">All films</Link>}>
          Seats you book show up here.
        </Notice>
      )}
      {unfinished.length > 0 && (
        <section className="unfinished" aria-labelledby="unfinished">
          <h2 id="unfinished">Not finished</h2>
          {rows(unfinished)}
        </section>
      )}
      {upcoming.length > 0 && (
        <section aria-labelledby="upcoming">
          <h2 id="upcoming">Coming up</h2>
          <ul className="timeline">
            {upcoming.map((b) => (
              <Upcoming key={b.bookingId} booking={b} detail={shows.get(b.showId)} onCancelled={onCancelled}
                onStale={check} />
            ))}
          </ul>
        </section>
      )}
      {past.length > 0 && (
        <section aria-labelledby="past">
          <h2 id="past">Earlier and cancelled</h2>
          {rows(past)}
        </section>
      )}
    </main>
  );
}

export function BookingsPage() {
  return (
    <RequireAuth>
      <Bookings />
    </RequireAuth>
  );
}
