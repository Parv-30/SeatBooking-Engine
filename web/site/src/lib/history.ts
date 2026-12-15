/* A list of bookings in words and in order. Every amount is one the server sent. No React. */
import type { Booking } from "../api/bookings";
import { formatPaise } from "./money";
import { type Phase, phaseOf } from "./phase";

const MOVING = new Set<Phase>(["reserving", "pay", "processing", "refunding"]);
const REFUND_MOVING = new Set(["REQUESTED", "PENDING", "UNKNOWN"]);
const DELAYED = "Refund delayed, our team is on it";

function refundWords({ status, amountPaise }: NonNullable<Booking["refund"]>): string {
  if (status === "FAILED_ESCALATED") return DELAYED;
  const amount = amountPaise === null ? null : formatPaise(amountPaise);
  if (status === "SETTLED") return amount ? `Refunded ${amount}` : "Refunded";
  return amount ? `Refund of ${amount} on its way` : "Refund on its way";
}

export function statusWords(booking: Pick<Booking, "status" | "paymentRequested" | "refund" | "showCancelled">): string {
  const { status, refund } = booking;
  // a customer's own cancel that cost a fee stays their own cancel
  if (booking.showCancelled && (phaseOf(booking) !== "cancelled" || refund?.feePaise === 0)) {
    return refund ? `Show cancelled. ${refundWords(refund)}` : "Show cancelled";
  }
  switch (phaseOf(booking)) {
    case "pay": return "Finish payment";
    case "reserving": return "Reserving your seats";
    case "processing": return "Waiting for the bank";
    case "confirmed": return "Confirmed";
    case "expired": return refund ? refundWords(refund) : "Payment time ran out";
    case "failed":
      if (refund) return refundWords(refund);
      return status === "FAILED_PAYMENT" ? "Payment failed" : "Seats were not available";
    case "refunding":
      if (refund) return refundWords(refund);
      return status === "COMPENSATING" ? "If your card was charged, the full amount comes back" : "Refund on its way";
    case "refunded": return refund ? refundWords(refund) : "Refunded";
    case "cancelled": {
      const word = status === "CANCELLATION_PENDING" ? "Cancelling" : "Cancelled";
      return refund ? `${word}. ${refundWords(refund)}` : word;
    }
  }
}

export interface Groups { unfinished: Booking[]; upcoming: Booking[]; past: Booking[] }

/** Unfinished (still to pay, or waiting), confirmed shows yet to start, and everything else in the server's order. */
export function groupBookings(list: readonly Booking[], now = Date.now()): Groups {
  const groups: Groups = { unfinished: [], upcoming: [], past: [] };
  for (const booking of list) {
    const phase = phaseOf(booking);
    // nothing is left to pay for or to go to at a cancelled show
    if (booking.showCancelled) groups.past.push(booking);
    else if (phase === "pay" || phase === "reserving" || phase === "processing") groups.unfinished.push(booking);
    else if (phase === "confirmed" && Date.parse(booking.showStartsAt) > now) groups.upcoming.push(booking);
    else groups.past.push(booking);
  }
  groups.upcoming.sort((a, b) => Date.parse(a.showStartsAt) - Date.parse(b.showStartsAt));
  return groups;
}

/** How long until the list is asked for again; null when nothing on it can change by itself. */
export function listDelay(list: readonly Booking[]): number | null {
  if (list.some((b) => b.status === "CANCELLATION_PENDING")) return 2000;
  const moving = list.some((b) => MOVING.has(phaseOf(b)) || REFUND_MOVING.has(b.refund?.status ?? ""));
  return moving ? 5000 : null;
}
