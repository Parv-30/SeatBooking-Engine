import type { Quote } from "../api/bookings";

export function cancelBlocked(q: Quote): string | null {
  if (q.cancellable) return null;
  return q.reason === "TOO_LATE" ? "Cancellation closes 4 hours before the show." : "This booking has nothing to refund.";
}
