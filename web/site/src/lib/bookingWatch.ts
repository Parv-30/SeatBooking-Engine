/* Follows one booking: asks while something can still change, and never takes silence for an answer. No React. */
import type { Booking } from "../api/bookings";
import { ApiError } from "../api/http";
import { pollDelay } from "./checkout";
import { phaseOf } from "./phase";

export interface BookingView {
  booking?: Booking;
  /** Set when asking again is no use: no such booking, or not signed in. */
  error?: ApiError;
  /** The last question got no answer. */
  shaky: boolean;
}

interface Deps {
  get(): Promise<Booking>;
  emit(view: BookingView): void;
}

const AFTER_SILENCE = 5000;

export function watchBooking({ get, emit }: Deps) {
  let view: BookingView = { shaky: false };
  let timer: ReturnType<typeof setTimeout> | undefined;
  let stopped = false;
  /** Only the answer to the newest question counts. */
  let turn = 0;
  let phase = "";
  let since = 0;

  const later = (ms: number) => {
    clearTimeout(timer);
    timer = setTimeout(ask, ms);
  };

  function take(booking: Booking) {
    emit((view = { booking, shaky: false }));
    const next = phaseOf(booking);
    if (next !== phase) {
      phase = next;
      since = Date.now();
    }
    const delay = pollDelay(next, Date.now() - since);
    if (delay === null) clearTimeout(timer);
    else later(delay);
  }

  async function ask() {
    clearTimeout(timer);
    const mine = ++turn;
    try {
      const booking = await get();
      if (!stopped && mine === turn) take(booking);
    } catch (cause) {
      if (stopped || mine !== turn) return;
      const error = cause instanceof ApiError ? cause : new ApiError(0, "UNAVAILABLE", {});
      if (error.status === 401 || error.status === 404) return emit((view = { ...view, error, shaky: false }));
      emit((view = { ...view, shaky: true }));
      later(AFTER_SILENCE);
    }
  }

  void ask();

  return {
    /** An answer that came another way, such as with the payment. */
    set(booking: Booking) {
      if (stopped) return;
      turn++;
      take(booking);
    },
    check: () => { if (!stopped) void ask(); },
    stop() {
      stopped = true;
      clearTimeout(timer);
    },
  };
}
