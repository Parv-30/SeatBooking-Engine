import type { Booking } from "../api/bookings";

export type Phase = "reserving" | "pay" | "processing" | "confirmed" | "failed" | "expired"
  | "refunding" | "refunded" | "cancelled";

const PHASES: Record<string, Phase> = {
  PENDING: "reserving", RESERVING_SEATS: "reserving", PAYMENT_UNKNOWN: "processing",
  CONFIRMING_SEATS: "processing", CONFIRMED: "confirmed", FAILED_SEATS_UNAVAILABLE: "failed",
  FAILED_PAYMENT: "failed", EXPIRED: "expired", COMPENSATING: "refunding", REFUND_PENDING: "refunding",
  REFUNDED: "refunded", CANCELLATION_PENDING: "cancelled", CANCELLED: "cancelled",
};

/** A status this page does not know is one that is still moving, never a failure. */
export function phaseOf(b: Pick<Booking, "status" | "paymentRequested">): Phase {
  if (b.status === "AWAITING_PAYMENT") return b.paymentRequested ? "processing" : "pay";
  return PHASES[b.status] ?? "processing";
}
