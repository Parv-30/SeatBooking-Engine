/* The checkout's decisions, apart from the page: what was typed, what a refusal means, what became of a booking. */
import type { Booking } from "../api/bookings";
import type { ApiError } from "../api/http";
import type { Card } from "../api/tokenize";
import { formatPaise } from "./money";
import { type Phase, phaseOf } from "./phase";

/** Null when the simulator could only refuse it. The numbers go nowhere but into the answer. */
export function readCard(
  typed: { number: string; month: string; year: string; cvc: string }, now = new Date(),
): Card | null {
  const number = typed.number.replace(/[\s-]/g, "");
  const month = typed.month.trim();
  const year = typed.year.trim();
  const cvc = typed.cvc.trim();
  if (!/^\d{12,19}$/.test(number) || !/^\d{1,2}$/.test(month) || !/^(\d{2}|20\d{2})$/.test(year) || !/^\d{3,4}$/.test(cvc)) {
    return null;
  }
  const expiryMonth = Number(month);
  const expiryYear = year.length === 2 ? 2000 + Number(year) : Number(year);
  if (expiryMonth < 1 || expiryMonth > 12) return null;
  // good through the last day of its month, in UTC, as the simulator counts
  if (Date.UTC(expiryYear, expiryMonth) <= now.getTime()) return null;
  return { number, expiryMonth, expiryYear, cvc };
}

/** How long until the booking is asked about again; null once nothing more will happen on this page. */
export function pollDelay(phase: Phase, inPhaseMs: number): number | null {
  if (phase === "reserving" || phase === "processing") return inPhaseMs < 60_000 ? 1500 : 5000;
  return phase === "pay" || phase === "refunding" ? 5000 : null;
}

const BUSY = "The box office is busy. Try again in a moment.";
const FAILED = "That did not work. Try again in a moment.";
/** No answer, or one that does not say whether the request took effect. */
const unsure = ({ status }: ApiError) => status === 0 || status === 429 || status >= 500;

export function tokenizeFailure({ status, code }: ApiError): string {
  if (code === "INVALID_CARD") return "Check the card details.";
  if (status === 429) return "Too many tries. Wait a minute, then try again.";
  if (status === 401) return "Card payment is not set up on this site.";
  return "The card service did not answer. Nothing was charged. Try again.";
}

/** `unsent`: the payment may or may not have arrived, so the same token and key are kept for another go. */
export function payFailure(error: ApiError): { unsent: boolean; text: string } {
  if (unsure(error)) return { unsent: true, text: "" };
  const text = error.code === "PAY_BY_EXPIRED" ? "The time to pay has passed."
    : error.code === "INVALID_CARD_TOKEN" ? "Check the card details."
    : error.code === "SHOW_CANCELLED" ? "This show was cancelled, so payment is closed."
    : error.code === "BOOKING_NOT_PAYABLE" ? "" : FAILED;
  return { unsent: false, text };
}

export interface CreateFailure {
  text: string;
  /** False when the booking may exist all the same, so the hold is kept for the same request. */
  settled: boolean;
  then: "stay" | "refetch";
}

export function createFailure(error: ApiError): CreateFailure {
  const answer = (settled: boolean, text: string, then: CreateFailure["then"] = "stay") => ({ settled, text, then });
  switch (error.code) {
    case "SHOW_CHANGED": return answer(true, "This show changed. Release your seats and choose again.", "refetch");
    case "PRICING_UNAVAILABLE": return answer(true, "Prices could not be read just now. Try again in a moment.");
    case "POLICY_UNAVAILABLE": return answer(true, "The refund terms could not be read just now. Try again in a moment.");
  }
  if (error.status === 429) return answer(false, BUSY);
  if (unsure(error)) return answer(false, "No answer yet. Press Continue to payment again. It will not book twice.");
  return answer(true, FAILED);
}

/** What to say while there is nothing to do but wait. `processing` does not mean any money has arrived. */
export function waitingOf(phase: Phase): { title: string; text: string } | null {
  if (phase === "reserving") return { title: "Reserving your seats", text: "This takes a moment. Keep this page open." };
  if (phase === "processing") return { title: "Checking your payment", text: "Waiting for the bank to confirm." };
  return null;
}

/** What to say once there is nothing left to do but read it; null while the booking is still going somewhere. */
export function outcomeOf(booking: Booking): { title: string; text: string } | null {
  const amount = formatPaise(booking.refund?.amountPaise ?? booking.amountPaise);
  const late = booking.refund?.status === "FAILED_ESCALATED" ? " It is delayed, and our team is on it." : "";
  const off = booking.showCancelled ? "The show was cancelled" : null;
  switch (phaseOf(booking)) {
    case "failed":
      if (off) return { title: off, text: "Nothing was charged." };
      return booking.status === "FAILED_PAYMENT"
        ? { title: "The payment did not go through", text: "Nothing was charged, and your seats have been let go." }
        : { title: "Those seats could not be reserved", text: "Nothing was charged." };
    case "expired": return { title: off ?? "The time to pay ran out", text: "Nothing was charged." };
    case "refunding":
      return {
        title: off ?? "We could not give you these seats",
        // without a refund the server has not said that the card was charged
        text: booking.status === "COMPENSATING" && !booking.refund
          ? "If your card was charged, the full amount comes back." : `${amount} is going back to your card.${late}`,
      };
    case "refunded":
      return { title: off ?? "We could not give you these seats", text: `${amount} has gone back to your card.` };
    case "cancelled": {
      const status = booking.refund?.status;
      const text = !status ? "There is nothing to pay."
        : status === "SETTLED" ? `${amount} has gone back to your card.` : `${amount} is going back to your card.${late}`;
      return { title: (booking.refund?.feePaise === 0 && off) || "This booking was cancelled", text };
    }
    default: return null;
  }
}
