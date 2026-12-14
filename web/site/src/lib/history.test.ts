import { expect, test } from "vitest";
import type { Booking } from "../api/bookings";
import { groupBookings, listDelay, statusWords } from "./history";

const NOW = Date.parse("2026-12-14T12:00:00Z");
const at = (status: string, extra: Partial<Booking> = {}) => ({
  bookingId: status, status, paymentRequested: true, refund: null, showStartsAt: "2026-12-20T12:00:00Z", ...extra,
}) as Booking;
const refund = (status: string, amountPaise: number | null = 45_000) =>
  ({ refund: { status, amountPaise, feePaise: null } });

test.each([
  [at("AWAITING_PAYMENT", { paymentRequested: false }), "Finish payment"],
  [at("RESERVING_SEATS"), "Reserving your seats"],
  [at("CONFIRMING_SEATS"), "Waiting for the bank"],
  [at("CONFIRMED"), "Confirmed"],
  [at("FAILED_PAYMENT"), "Payment failed"],
  [at("FAILED_SEATS_UNAVAILABLE"), "Seats were not available"],
  [at("EXPIRED"), "Payment time ran out"],
  [at("COMPENSATING"), "If your card was charged, the full amount comes back"],
  [at("COMPENSATING", refund("PENDING")), "Refund of ₹450 on its way"],
  [at("REFUNDED"), "Refunded"],
  [at("CANCELLATION_PENDING", refund("REQUESTED")), "Cancelling. Refund of ₹450 on its way"],
  [at("CANCELLED", refund("PENDING")), "Cancelled. Refund of ₹450 on its way"],
  [at("CANCELLED", refund("UNKNOWN")), "Cancelled. Refund of ₹450 on its way"],
  [at("CANCELLED", refund("SETTLED")), "Cancelled. Refunded ₹450"],
  [at("CANCELLED", refund("FAILED_ESCALATED")), "Cancelled. Refund delayed, our team is on it"],
  [at("CANCELLED"), "Cancelled"],
  [at("REFUND_PENDING", refund("PENDING", null)), "Refund on its way"],
  [at("REFUNDED", refund("SETTLED", null)), "Refunded"],
])("says where a booking stands: $1", (booking, words) => {
  expect(statusWords(booking)).toBe(words);
});

test("puts unfinished bookings first, upcoming ones in show order, the rest as they came", () => {
  const later = at("CONFIRMED", { bookingId: "later", showStartsAt: "2026-12-22T12:00:00Z" });
  const sooner = at("CONFIRMED", { bookingId: "sooner", showStartsAt: "2026-12-15T12:00:00Z" });
  const started = at("CONFIRMED", { bookingId: "started", showStartsAt: "2026-12-14T11:00:00Z" });
  const unpaid = at("AWAITING_PAYMENT", { paymentRequested: false });
  const moving = at("PAYMENT_UNKNOWN");
  const cancelled = at("CANCELLED");
  const groups = groupBookings([later, cancelled, unpaid, started, sooner, moving], NOW);
  expect(groups.unfinished).toEqual([unpaid, moving]);
  expect(groups.upcoming).toEqual([sooner, later]);
  expect(groups.past).toEqual([cancelled, started]);
});

test("asks again every 2 s while a cancel is pending, every 5 s while something is moving, else not", () => {
  expect(listDelay([at("CONFIRMED"), at("CANCELLATION_PENDING", refund("REQUESTED"))])).toBe(2000);
  expect(listDelay([at("CANCELLED", refund("PENDING"))])).toBe(5000);
  expect(listDelay([at("AWAITING_PAYMENT", { paymentRequested: false })])).toBe(5000);
  expect(listDelay([at("COMPENSATING")])).toBe(5000);
  expect(listDelay([
    at("CONFIRMED"), at("CANCELLED", refund("SETTLED")), at("CANCELLED", refund("FAILED_ESCALATED")),
    at("EXPIRED"), at("REFUNDED"),
  ])).toBeNull();
});

const off = (status: string, fee: number | null, extra: Partial<Booking> = {}) => at(status, {
  showCancelled: true, refund: fee === null ? null : { status: "PENDING", amountPaise: 45_000, feePaise: fee }, ...extra,
});

test.each([
  [off("CANCELLATION_PENDING", 0), "Show cancelled. Refund of ₹450 on its way"],
  [off("CANCELLED", 0), "Show cancelled. Refund of ₹450 on its way"],
  [off("CANCELLED", 5_000), "Cancelled. Refund of ₹450 on its way"],
  [off("REFUNDED", 0), "Show cancelled. Refund of ₹450 on its way"],
  [off("EXPIRED", null), "Show cancelled"],
  [off("AWAITING_PAYMENT", null, { paymentRequested: false }), "Show cancelled"],
  [off("CONFIRMED", null), "Show cancelled"],
])("says that the show was cancelled: $1", (booking, words) => {
  expect(statusWords(booking)).toBe(words);
});

test("nothing of a cancelled show is still to pay or coming up", () => {
  const unpaid = off("AWAITING_PAYMENT", null, { paymentRequested: false });
  const confirmed = off("CONFIRMED", null);
  expect(groupBookings([unpaid, confirmed], NOW)).toEqual({ unfinished: [], upcoming: [], past: [unpaid, confirmed] });
});
