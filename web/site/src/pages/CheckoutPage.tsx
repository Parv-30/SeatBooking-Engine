/*
 * One booking, from reserved to confirmed: the order as a paper receipt on the left, the card on the right. The card
 * fields have no names and are never held in state, so their values exist only in the inputs and in the one request to
 * the card service.
 */
import { type CSSProperties, type FormEvent, useCallback, useEffect, useEffectEvent, useRef, useState } from "react";
import { Link, Navigate, useParams } from "react-router";
import { type Booking, getBooking, pay } from "../api/bookings";
import { ApiError } from "../api/http";
import { tokenize } from "../api/tokenize";
import type { Tier } from "../api/types";
import { RequireAuth, useAuth } from "../auth/auth";
import { Countdown } from "../components/Countdown";
import { Failed, Notice } from "../components/State";
import { showById } from "../data/catalog";
import { useCredit, useLoad } from "../data/store";
import { type BookingView, watchBooking } from "../lib/bookingWatch";
import { outcomeOf, payFailure, readCard, tokenizeFailure } from "../lib/checkout";
import { dayName, relativeDay, timeOfDay } from "../lib/format";
import { clearBooked } from "../lib/holding";
import { formatPaise } from "../lib/money";
import { type Phase, phaseOf } from "../lib/phase";
import { usePalette, usePosterSrc } from "../lib/usePoster";
import "./CheckoutPage.css";

const TIER_NAMES: Record<Tier, string> = { PREMIUM: "Premium", GOLD: "Gold", SILVER: "Silver" };
/** Booking's reservation window less its margin: what a full ring stands for. */
const PAY_MS = 9 * 60_000;

const failureOf = (cause: unknown) => (cause instanceof ApiError ? cause : new ApiError(-1, "BUG", {}));

function useBooking(bookingId: string) {
  const { token } = useAuth();
  const [view, setView] = useState<BookingView>({ shaky: false });
  const watch = useRef<ReturnType<typeof watchBooking> | null>(null);

  const read = useEffectEvent(async () => {
    const bearer = await token();
    if (!bearer) throw new ApiError(401, "UNAUTHORIZED", {});
    return getBooking(bearer, bookingId);
  });
  useEffect(() => {
    const started = watchBooking({ get: () => read(), emit: setView });
    watch.current = started;
    return () => started.stop();
  }, [bookingId]);

  return {
    ...view,
    set: (booking: Booking) => watch.current?.set(booking),
    check: () => watch.current?.check(),
  };
}

function Receipt({ booking, phase }: { booking: Booking; phase: Phase }) {
  const { data } = useLoad(`show:${booking.showId}`, () => showById(booking.showId));
  useCredit(data?.attribution);
  const show = data?.show;
  const zone = show?.venueTz ?? "Asia/Kolkata";
  const [src, onError] = usePosterSrc({ title: show?.movieTitle ?? "SeatFlow", posterUrl: show?.posterUrl ?? null });
  const palette = usePalette(src);
  const reserved = phase === "pay" || phase === "processing";

  return (
    <section className="receipt" aria-label="Your order"
      style={{ "--poster-a": palette.a, "--poster-b": palette.b } as CSSProperties}>
      <div className="receipt-paper">
        <header>
          <img src={src} alt="" crossOrigin="anonymous" onError={onError} />
          <div>
            <h1>{show?.movieTitle ?? "Your booking"}</h1>
            {show && <p>{show.venueName}, {show.screenName}, {show.city}</p>}
            <p>
              {relativeDay(booking.showStartsAt, zone)}, {dayName(booking.showStartsAt, zone)} at{" "}
              {timeOfDay(booking.showStartsAt, zone)}
            </p>
          </div>
        </header>
        <ul>
          {booking.seats.map((seat) => (
            <li key={seat.seatId} data-tier={seat.tier}>
              <b className="num">{seat.seatId}</b>
              <span>{TIER_NAMES[seat.tier]}</span>
              <em className="num">{formatPaise(seat.pricePaise)}</em>
            </li>
          ))}
        </ul>
        <p className="receipt-total">
          <span>Total</span>
          <strong className="num">{formatPaise(booking.amountPaise)}</strong>
        </p>
        {reserved && booking.reservedUntil && (
          <p className="receipt-until">Your seats stay reserved until {timeOfDay(booking.reservedUntil, zone)}.</p>
        )}
      </div>
    </section>
  );
}

function PayPanel({ booking, onPaid, onCheck }: { booking: Booking; onPaid(b: Booking): void; onCheck(): void }) {
  const { token, signIn } = useAuth();
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState("");
  /** A card token whose payment had no definite answer. In memory only. */
  const [unsent, setUnsent] = useState<string | null>(null);
  const [lapsed, setLapsed] = useState(false);
  const working = useRef(false);
  const number = useRef<HTMLInputElement>(null);
  const month = useRef<HTMLInputElement>(null);
  const year = useRef<HTMLInputElement>(null);
  const cvc = useRef<HTMLInputElement>(null);
  const lapse = useCallback(() => setLapsed(true), []);
  const recheck = useEffectEvent(onCheck);
  useEffect(() => { if (lapsed) recheck(); }, [lapsed]);

  const send = async (cardToken: string) => {
    const bearer = await token();
    if (!bearer) return signIn();
    try {
      const answer = await pay(bearer, booking.bookingId, cardToken);
      setUnsent(null);
      onPaid(answer);
    } catch (cause) {
      const error = failureOf(cause);
      if (error.status === 401) return signIn();
      const failure = payFailure(error);
      setUnsent(failure.unsent ? cardToken : null);
      setProblem(failure.text);
      onCheck();
    }
  };

  const once = async (step: () => Promise<void>) => {
    if (working.current) return;
    working.current = true;
    setBusy(true);
    setProblem("");
    try {
      await step();
    } finally {
      working.current = false;
      setBusy(false);
    }
  };

  const submit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const form = event.currentTarget;
    void once(async () => {
      const card = readCard({
        number: number.current!.value, month: month.current!.value, year: year.current!.value, cvc: cvc.current!.value,
      });
      if (!card) return setProblem("Check the card details.");
      let cardToken: string;
      try {
        cardToken = await tokenize(card);
      } catch (cause) {
        return setProblem(tokenizeFailure(failureOf(cause)));
      }
      form.reset();
      await send(cardToken);
    });
  };

  if (unsent) {
    return (
      <div className="till-state">
        <h2>No answer yet</h2>
        <p role="status">We have not heard whether your payment arrived. Sending it again will not charge you twice.</p>
        <button type="button" className="button" disabled={busy} onClick={() => void once(() => send(unsent))}>
          {busy ? "Sending" : "Send again"}
        </button>
      </div>
    );
  }

  return (
    <>
      <h2>Pay by card</h2>
      {booking.payBy && <Countdown until={Date.parse(booking.payBy)} total={PAY_MS} label="Left to pay" onDone={lapse} />}
      <form className="card-form" method="post" noValidate onSubmit={submit}>
        <label className="wide">
          Card number
          <input ref={number} inputMode="numeric" autoComplete="cc-number" maxLength={23} />
        </label>
        <label>
          Expiry month
          <input ref={month} inputMode="numeric" autoComplete="cc-exp-month" maxLength={2} placeholder="MM" />
        </label>
        <label>
          Expiry year
          <input ref={year} inputMode="numeric" autoComplete="cc-exp-year" maxLength={4} placeholder="YYYY" />
        </label>
        <label>
          CVC
          <input ref={cvc} type="password" inputMode="numeric" autoComplete="cc-csc" maxLength={4} />
        </label>
        <p className="card-problem wide" role="alert">{problem}</p>
        <button type="submit" className="button wide" disabled={busy}>
          {busy ? "Sending" : `Pay ${formatPaise(booking.amountPaise)}`}
        </button>
      </form>
      {lapsed && <p className="till-note" role="status">The time to pay has passed. Checking your booking.</p>}
      <p className="till-note">
        Test cards only. <span className="num">4111 1111 1111 1111</span> succeeds,{" "}
        <span className="num">4000 0000 0000 0002</span> is declined.
      </p>
    </>
  );
}

const Waiting = ({ title, text }: { title: string; text: string }) => (
  <div className="till-state" role="status">
    <span className="waiting" aria-hidden="true"><i /><i /><i /></span>
    <h2>{title}</h2>
    <p>{text}</p>
  </div>
);

function Checkout({ bookingId }: { bookingId: string }) {
  const { booking, error, shaky, set, check } = useBooking(bookingId);
  const { signIn } = useAuth();
  const phase = booking && phaseOf(booking);
  const outcome = booking ? outcomeOf(booking) : null;
  const showId = booking?.showId;
  const over = !!outcome || phase === "confirmed";

  useEffect(() => { if (showId && over) clearBooked(showId, bookingId); }, [showId, over, bookingId]);
  const signedOut = error?.status === 401;
  useEffect(() => { if (signedOut) signIn(); }, [signedOut, signIn]);

  if (error && !signedOut) {
    return (
      <main className="notice-page">
        {error.status === 404 ? (
          <Notice title="No such booking" action={<Link to="/movies" viewTransition className="button">All films</Link>}>
            It may belong to another account.
          </Notice>
        ) : <Failed what="Your booking" onRetry={check} />}
      </main>
    );
  }
  if (!booking || !phase) {
    return (
      <main className="checkout-wait">
        <div className="loading" role="status" aria-label="Loading your booking"><i /><i /><i /></div>
        {shaky && <p role="status">The box office is not answering. Asking again.</p>}
      </main>
    );
  }
  if (phase === "confirmed") return <Navigate to={`/bookings/${bookingId}`} replace state={{ fresh: true }} />;

  return (
    <main className="checkout">
      <Receipt booking={booking} phase={phase} />
      <section className="till" aria-label="Payment" data-phase={phase}>
        {phase === "pay" && <PayPanel booking={booking} onPaid={set} onCheck={check} />}
        {phase === "reserving" && <Waiting title="Reserving your seats" text="This takes a moment. Keep this page open." />}
        {phase === "processing" && <Waiting title="Payment received" text="Waiting for the bank to confirm." />}
        {outcome && (
          <Notice title={outcome.title} action={
            phase === "failed" || phase === "expired"
              ? <Link to={`/shows/${booking.showId}`} viewTransition className="button">Choose seats again</Link>
              : <Link to="/movies" viewTransition className="button">All films</Link>
          }>
            {outcome.text}
          </Notice>
        )}
        {shaky && <p className="till-note" role="status">The box office missed a beat. Asking again.</p>}
      </section>
    </main>
  );
}

export function CheckoutPage() {
  const { bookingId = "" } = useParams();
  return (
    <RequireAuth>
      <Checkout key={bookingId} bookingId={bookingId} />
    </RequireAuth>
  );
}
