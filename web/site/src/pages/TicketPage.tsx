/*
 * A booking's tickets, fed out of a printer slot when it has just been paid. The tokens are held by this page's state
 * only: never in storage, the address, history or the read cache. A booking that is not confirmed says where it stands
 * and no token is asked for.
 */
import { useReducedMotion } from "motion/react";
import { type CSSProperties, useEffect, useEffectEvent, useState } from "react";
import { Link, useLocation, useParams } from "react-router";
import { type Booking, tickets, type TicketToken } from "../api/bookings";
import { ApiError } from "../api/http";
import { RequireAuth, useAuth } from "../auth/auth";
import { PaymentJourney } from "../components/PaymentJourney";
import { Failed, Notice } from "../components/State";
import { TicketStub } from "../components/TicketStub";
import { showById } from "../data/catalog";
import { useCredit, useLoad } from "../data/store";
import { outcomeOf } from "../lib/checkout";
import { dayName, timeOfDay } from "../lib/format";
import { journeyOf } from "../lib/journey";
import { phaseOf } from "../lib/phase";
import { useBooking } from "../lib/useBooking";
import { usePalette, usePosterSrc } from "../lib/usePoster";
import "./TicketPage.css";

const Loading = () => (
  <div className="loading" role="status" aria-label="Loading your tickets"><i /><i /><i /></div>
);

const mine = <Link to="/bookings" viewTransition className="button">My bookings</Link>;

function useTickets(bookingId: string, recheck: () => void) {
  const { token, signIn } = useAuth();
  const [state, setState] = useState<{ tickets?: TicketToken[]; failed?: boolean }>({});
  const [round, setRound] = useState(0);
  const refused = useEffectEvent((cause: unknown) => {
    const error = cause instanceof ApiError ? cause : null;
    if (error?.status === 401) return signIn();
    // cancelled meanwhile: the booking says what it is now
    if (error?.code === "BOOKING_NOT_CONFIRMED") recheck();
    setState({ failed: true });
  });
  useEffect(() => {
    let live = true;
    token()
      .then((bearer) => {
        if (!bearer) throw new ApiError(401, "UNAUTHORIZED", {});
        return tickets(bearer, bookingId);
      })
      .then((answer) => { if (live) setState({ tickets: answer }); }, (cause) => { if (live) refused(cause); });
    return () => { live = false; };
  }, [token, bookingId, round]);
  const retry = () => {
    setState({});
    setRound((n) => n + 1);
  };
  return { ...state, retry };
}

function Tickets({ booking, fresh, recheck }: { booking: Booking; fresh: boolean; recheck(): void }) {
  const reduce = useReducedMotion();
  const printing = fresh && !reduce;
  const [printed, setPrinted] = useState(false);
  const [torn, setTorn] = useState(false);
  const { tickets: list, failed, retry } = useTickets(booking.bookingId, recheck);
  const { data } = useLoad(`show:${booking.showId}`, () => showById(booking.showId));
  useCredit(data?.attribution);
  const show = data?.show;
  const zone = show?.venueTz ?? "Asia/Kolkata";
  const [src] = usePosterSrc({ title: show?.movieTitle ?? "SeatFlow", posterUrl: show?.posterUrl ?? null });
  const palette = usePalette(src);

  if (failed) return <Failed what="Your tickets" onRetry={retry} />;
  if (!list) return <Loading />;
  if (list.length === 0) {
    return <Notice title="No tickets to show" action={mine}>This booking has no ticket that can be used.</Notice>;
  }
  return (
    <section className="printer" data-printing={printing || undefined}
      style={{ "--poster-a": palette.a, "--poster-b": palette.b } as CSSProperties}>
      <header>
        <h1>{fresh ? "Your seats are booked" : list.length > 1 ? "Your tickets" : "Your ticket"}</h1>
        <p>One code for each seat. A copy goes to your email.</p>
      </header>
      <div className="ticket-slot" aria-hidden="true" />
      <div className="mouth">
        <ul className="feed" onAnimationEnd={(e) => { if (e.target === e.currentTarget) setPrinted(true); }}>
          {list.map((ticket, i) => (
            <TicketStub key={ticket.ticketId} ticket={ticket} order={i} torn={torn}
              seat={booking.seats.find((s) => s.seatId === ticket.seatId)}
              film={show?.movieTitle ?? "Your film"}
              place={show ? `${show.venueName}, ${show.screenName}, ${show.city}` : ""}
              when={`${dayName(booking.showStartsAt, zone)} at ${timeOfDay(booking.showStartsAt, zone)}`} />
          ))}
        </ul>
      </div>
      <p className="printer-actions">
        {printing && printed && !torn && (
          <button type="button" className="button" onClick={() => setTorn(true)}>Tear off</button>
        )}
        <Link to="/bookings" viewTransition className="button quiet">My bookings</Link>
      </p>
    </section>
  );
}

/** Where a booking stands when it has no tickets to show. */
function NotConfirmed({ booking }: { booking: Booking }) {
  const outcome = outcomeOf(booking);
  if (outcome) return <Notice title={outcome.title} action={mine}>{outcome.text}</Notice>;
  const unpaid = phaseOf(booking) === "pay";
  return (
    <Notice title={unpaid ? "This booking is not paid yet" : "Not confirmed yet"} action={
      <Link to={`/checkout/${booking.bookingId}`} viewTransition className="button">
        {unpaid ? "Finish payment" : "See progress"}
      </Link>
    }>
      {unpaid ? "Your tickets appear here once the payment is confirmed." : "This page changes by itself when it is."}
    </Notice>
  );
}

function Ticket({ bookingId }: { bookingId: string }) {
  const { booking, error, shaky, check } = useBooking(bookingId);
  const { signIn } = useAuth();
  const fresh = !!(useLocation().state as { fresh?: boolean } | null)?.fresh;
  const signedOut = error?.status === 401;
  useEffect(() => { if (signedOut) signIn(); }, [signedOut, signIn]);

  return (
    <main className="ticket-page">
      {error && !signedOut ? (
        error.status === 404
          ? <Notice title="No such booking" action={mine}>It may belong to another account.</Notice>
          : <Failed what="Your booking" onRetry={check} />
      ) : !booking ? (
        <>
          <Loading />
          {shaky && <p role="status">The box office is not answering. Asking again.</p>}
        </>
      ) : (
        <>
          {phaseOf(booking) === "confirmed"
            ? <Tickets booking={booking} fresh={fresh} recheck={check} />
            : <NotConfirmed booking={booking} />}
          <PaymentJourney compact steps={journeyOf(booking)} />
        </>
      )}
    </main>
  );
}

export function TicketPage() {
  const { bookingId = "" } = useParams();
  return (
    <RequireAuth>
      <Ticket key={bookingId} bookingId={bookingId} />
    </RequireAuth>
  );
}
