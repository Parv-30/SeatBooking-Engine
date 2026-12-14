/* Follows the customer's bookings while anything on them can still change. No React. */
import type { Booking } from "../api/bookings";
import { ApiError } from "../api/http";
import { listDelay } from "./history";

export interface ListView {
  bookings?: Booking[];
  /** Set when asking again by itself is no use: a refusal, such as not being signed in. */
  error?: ApiError;
  /** The last question got no answer. */
  shaky: boolean;
}

interface Deps {
  get(): Promise<Booking[]>;
  emit(view: ListView): void;
}

const AFTER_SILENCE = 5000;

export function watchBookings({ get, emit }: Deps) {
  let view: ListView = { shaky: false };
  let timer: ReturnType<typeof setTimeout> | undefined;
  let stopped = false;
  /** Only the answer to the newest question counts. */
  let turn = 0;

  const later = (ms: number | null) => {
    clearTimeout(timer);
    if (ms !== null) timer = setTimeout(ask, ms);
  };

  function take(bookings: Booking[]) {
    emit((view = { bookings, shaky: false }));
    later(listDelay(bookings));
  }

  async function ask() {
    clearTimeout(timer);
    const mine = ++turn;
    try {
      const bookings = await get();
      if (!stopped && mine === turn) take(bookings);
    } catch (cause) {
      if (stopped || mine !== turn) return;
      const error = cause instanceof ApiError ? cause : new ApiError(0, "UNAVAILABLE", {});
      // a definite refusal will be the same next time
      if (error.status >= 400 && error.status < 500 && error.status !== 429) {
        return emit((view = { ...view, error, shaky: false }));
      }
      emit((view = { ...view, shaky: true }));
      later(AFTER_SILENCE);
    }
  }

  void ask();

  return {
    /** One booking's newer answer, such as the one that came with its cancel. */
    set(booking: Booking) {
      if (stopped || !view.bookings) return;
      turn++;
      take(view.bookings.map((b) => (b.bookingId === booking.bookingId ? booking : b)));
    },
    check: () => { if (!stopped) void ask(); },
    stop() {
      stopped = true;
      clearTimeout(timer);
    },
  };
}
