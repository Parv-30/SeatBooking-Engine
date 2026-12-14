import { expect, test } from "vitest";
import type { Booking } from "../api/bookings";
import { ApiError } from "../api/http";
import { createFailure, outcomeOf, payFailure, pollDelay, readCard, tokenizeFailure, waitingOf } from "./checkout";

const error = (status: number, code: string) => new ApiError(status, code, {});
const now = new Date("2026-12-14T00:00:00Z");

test("reads a card as typed", () => {
  expect(readCard({ number: "4111 1111 1111 1111", month: "04", year: "30", cvc: " 123 " }, now))
    .toEqual({ number: "4111111111111111", expiryMonth: 4, expiryYear: 2030, cvc: "123" });
  expect(readCard({ number: "4111-1111-1111-1111", month: "12", year: "2031", cvc: "1234" }, now))
    .toMatchObject({ expiryYear: 2031 });
});

test.each([
  ["", "12", "30", "123"], ["4111", "12", "30", "123"], ["4111 1111 1111 111a", "12", "30", "123"],
  ["4111111111111111", "13", "30", "123"], ["4111111111111111", "0", "30", "123"],
  ["4111111111111111", "12", "3", "123"], ["4111111111111111", "11", "2026", "123"],
  ["4111111111111111", "12", "30", "12"],
])("refuses %s %s/%s %s before anything is sent", (number, month, year, cvc) => {
  expect(readCard({ number, month, year, cvc }, now)).toBeNull();
});

test("asks quickly while something is moving, slower after a minute, and not once it is over", () => {
  expect(pollDelay("reserving", 0)).toBe(1500);
  expect(pollDelay("processing", 59_000)).toBe(1500);
  expect(pollDelay("processing", 60_000)).toBe(5000);
  expect(pollDelay("pay", 0)).toBe(5000);
  expect(pollDelay("refunding", 0)).toBe(5000);
  for (const phase of ["confirmed", "failed", "expired", "refunded", "cancelled"] as const) {
    expect(pollDelay(phase, 0)).toBeNull();
  }
});

test("a payment with no definite answer is kept, never called failed", () => {
  for (const unsure of [error(0, "UNREACHABLE"), error(500, "UNAVAILABLE"), error(503, "DB_UNAVAILABLE"), error(429, "TOO_MANY_REQUESTS")]) {
    expect(payFailure(unsure)).toEqual({ unsent: true, text: "" });
  }
  expect(payFailure(error(409, "PAY_BY_EXPIRED"))).toEqual({ unsent: false, text: "The time to pay has passed." });
  expect(payFailure(error(409, "BOOKING_NOT_PAYABLE"))).toEqual({ unsent: false, text: "" });
  expect(payFailure(error(400, "INVALID_CARD_TOKEN")).text).toBe("Check the card details.");
});

test("says what went wrong at the card service without calling it a charge", () => {
  expect(tokenizeFailure(error(422, "INVALID_CARD"))).toBe("Check the card details.");
  expect(tokenizeFailure(error(429, "RATE_LIMITED"))).toContain("Too many tries");
  expect(tokenizeFailure(error(401, "BAD_KEY"))).toBe("Card payment is not set up on this site.");
  expect(tokenizeFailure(error(0, "UNREACHABLE"))).toContain("Nothing was charged");
});

test("knows whether a booking can have been made", () => {
  expect(createFailure(error(0, "UNREACHABLE"))).toMatchObject({ settled: false, then: "stay" });
  expect(createFailure(error(503, "DB_UNAVAILABLE"))).toMatchObject({ settled: false });
  expect(createFailure(error(429, "TOO_MANY_REQUESTS"))).toMatchObject({ settled: false });
  expect(createFailure(error(503, "PRICING_UNAVAILABLE"))).toMatchObject({ settled: true, then: "stay" });
  expect(createFailure(error(503, "POLICY_UNAVAILABLE"))).toMatchObject({ settled: true });
  expect(createFailure(error(409, "SHOW_CHANGED"))).toMatchObject({ settled: true, then: "refetch" });
});

const booking = (status: string, extra: Partial<Booking> = {}) =>
  ({ status, amountPaise: 50_000, refund: null, paymentRequested: true, ...extra }) as Booking;

test("tells what became of a booking", () => {
  expect(outcomeOf(booking("FAILED_PAYMENT"))?.text).toContain("Nothing was charged");
  expect(outcomeOf(booking("FAILED_SEATS_UNAVAILABLE"))?.title).toBe("Those seats could not be reserved");
  expect(outcomeOf(booking("EXPIRED"))?.title).toBe("The time to pay ran out");
  // no refund yet, so no proof that the card was ever charged
  expect(outcomeOf(booking("COMPENSATING"))).toEqual({
    title: "We could not give you these seats", text: "If your card was charged, the full amount comes back.",
  });
  expect(outcomeOf(booking("COMPENSATING", { refund: { status: "PENDING", amountPaise: 50_000, feePaise: 0 } }))?.text)
    .toBe("₹500 is going back to your card.");
  expect(outcomeOf(booking("REFUNDED", { refund: { status: "SETTLED", amountPaise: 45_000, feePaise: 0 } }))?.text)
    .toBe("₹450 has gone back to your card.");
  expect(outcomeOf(booking("REFUND_PENDING", { refund: { status: "FAILED_ESCALATED", amountPaise: null, feePaise: null } }))?.text)
    .toBe("₹500 is going back to your card. It is delayed, and our team is on it.");
  expect(outcomeOf(booking("CONFIRMED"))).toBeNull();
});

test("a cancelled booking says where its refund is", () => {
  const cancelled = (status: string) =>
    outcomeOf(booking("CANCELLED", { refund: { status, amountPaise: 45_000, feePaise: 5_000 } }));
  expect(cancelled("PENDING")).toEqual({ title: "This booking was cancelled", text: "₹450 is going back to your card." });
  expect(cancelled("SETTLED")?.text).toBe("₹450 has gone back to your card.");
  expect(cancelled("FAILED_ESCALATED")?.text).toBe("₹450 is going back to your card. It is delayed, and our team is on it.");
  expect(outcomeOf(booking("CANCELLED"))?.text).toBe("There is nothing to pay.");
});

test("waiting never says the money arrived: the request was only accepted", () => {
  expect(waitingOf("processing")).toEqual({ title: "Checking your payment", text: "Waiting for the bank to confirm." });
  expect(waitingOf("reserving")?.title).toBe("Reserving your seats");
  for (const phase of ["pay", "confirmed", "failed", "expired", "refunding", "refunded", "cancelled"] as const) {
    expect(waitingOf(phase)).toBeNull();
  }
});

test("says that a show was cancelled, and keeps a customer's own cancel as it was", () => {
  const paid = (feePaise: number) => booking("CANCELLED", {
    showCancelled: true, refund: { status: "PENDING", amountPaise: 45_000, feePaise },
  });
  expect(outcomeOf(booking("EXPIRED", { showCancelled: true })))
    .toEqual({ title: "The show was cancelled", text: "Nothing was charged." });
  expect(outcomeOf(paid(0))).toEqual({ title: "The show was cancelled", text: "₹450 is going back to your card." });
  expect(outcomeOf(paid(5_000))?.title).toBe("This booking was cancelled");
  expect(payFailure(error(409, "SHOW_CANCELLED")))
    .toEqual({ unsent: false, text: "This show was cancelled, so payment is closed." });
});
