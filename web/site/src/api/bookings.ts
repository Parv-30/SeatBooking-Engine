/*
 * Booking's customer API, through the gateway (services/booking: BookingController). Every key is derived from what it
 * acts on, so a retry or a reload sends the same one.
 */
import type { Hold } from "./seats";
import { request } from "./http";
import type { Tier } from "./types";

export interface Booking {
  bookingId: string; status: string; statusReason: string | null; showId: string; showStartsAt: string;
  seats: { seatId: string; tier: Tier; pricePaise: number }[]; amountPaise: number; currency: string;
  reservedUntil: string | null; payBy: string | null; paymentRequested: boolean; showCancelled?: boolean;
  refund: { status: string; amountPaise: number | null; feePaise: number | null } | null;
}
export interface Quote { percent: number; refundPaise: number; feePaise: number; cancellable: boolean; reason: string | null }
export interface TicketToken { ticketId: string; seatId: string; token: string }

const one = (bookingId: string) => `/v1/bookings/${encodeURIComponent(bookingId)}`;

export const createBooking = (
  token: string, showId: string, showVersion: number, { holdId, fencing, seatIds }: Pick<Hold, "holdId" | "fencing" | "seatIds">,
) => request<Booking>("/v1/bookings", {
  method: "POST", token, idempotencyKey: `create-${holdId}`,
  // named field by field: Booking answers 400 to any it does not know
  body: { showId, showVersion, holdId, fencing: { generation: fencing.generation, counter: fencing.counter }, seatIds },
});

export const pay = (token: string, bookingId: string, cardToken: string) =>
  request<Booking>(`${one(bookingId)}/pay`, {
    method: "POST", token, idempotencyKey: `pay-${bookingId}`, body: { cardToken },
  });

export const getBooking = (token: string, bookingId: string) => request<Booking>(one(bookingId), { token });

/** Booking gives 100 at most, newest first. */
export const listBookings = (token: string) => request<Booking[]>("/v1/bookings?limit=100", { token });

export const quote = (token: string, bookingId: string) =>
  request<Quote>(`${one(bookingId)}/cancellation-quote`, { token });

export const cancel = (token: string, bookingId: string, expectedRefundPaise: number) =>
  request<Booking>(`${one(bookingId)}/cancel`, {
    method: "POST", token, idempotencyKey: `cancel-${bookingId}`, body: { expectedRefundPaise },
  });

export const tickets = (token: string, bookingId: string) =>
  request<TicketToken[]>(`${one(bookingId)}/tickets`, { token });
