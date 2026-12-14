import { expect, test } from "vitest";
import type { Booking } from "../api/bookings";
import { type CardSignal, journeyOf } from "./journey";

const booking = (status: string, extra: Partial<Booking> = {}) =>
  ({ status, amountPaise: 50_000, refund: null, paymentRequested: true, ...extra }) as Booking;
const refundOf = (status: string) => ({ refund: { status, amountPaise: 45_000, feePaise: 5_000 } });
const states = (b: Booking, signal?: CardSignal) =>
  Object.fromEntries(journeyOf(b, signal).map((s) => [s.id, s.state]));
const textOf = (b: Booking, id: string) => journeyOf(b).find((s) => s.id === id)?.text;

test("seats and ticket are SeatFlow's, card, charge and refund are Ledger's", () => {
  const steps = journeyOf(booking("REFUNDED", refundOf("SETTLED")));
  expect(steps.map((s) => `${s.id}:${s.by}`))
    .toEqual(["seats:seatflow", "card:ledger", "charge:ledger", "ticket:seatflow", "refund:ledger"]);
});

test("reserving: only the seats are in hand", () => {
  for (const status of ["PENDING", "RESERVING_SEATS"]) {
    expect(states(booking(status, { paymentRequested: false })))
      .toEqual({ seats: "active", card: "todo", charge: "todo", ticket: "todo" });
  }
});

test("before paying, the card step follows what the card service and SeatFlow answered", () => {
  const unpaid = booking("AWAITING_PAYMENT", { paymentRequested: false });
  expect(states(unpaid)).toEqual({ seats: "done", card: "active", charge: "todo", ticket: "todo" });
  expect(states(unpaid, "sending")).toMatchObject({ card: "active", charge: "todo" });
  expect(states(unpaid, "tokenized")).toMatchObject({ card: "done", charge: "todo" });
  expect(states(unpaid, "unanswered")).toMatchObject({ card: "done", charge: "unsure", ticket: "todo" });
});

test("an accepted payment request is not a charge", () => {
  expect(states(booking("AWAITING_PAYMENT"))).toEqual({ seats: "done", card: "done", charge: "active", ticket: "todo" });
});

test("an unknown outcome is neither done nor failed", () => {
  expect(states(booking("PAYMENT_UNKNOWN"))).toEqual({ seats: "done", card: "done", charge: "unsure", ticket: "todo" });
  expect(textOf(booking("PAYMENT_UNKNOWN"), "charge")).toContain("not a failure");
});

test("charged once Booking has the matched confirmation, the ticket only when confirmed", () => {
  expect(states(booking("CONFIRMING_SEATS"))).toEqual({ seats: "done", card: "done", charge: "done", ticket: "active" });
  expect(states(booking("CONFIRMED"))).toEqual({ seats: "done", card: "done", charge: "done", ticket: "done" });
});

test("a status this page does not know claims nothing", () => {
  expect(states(booking("SOMETHING_NEW"))).toEqual({ seats: "unsure", card: "done", charge: "unsure", ticket: "todo" });
});

test("failures that charged nothing", () => {
  expect(states(booking("FAILED_PAYMENT"))).toEqual({ seats: "done", card: "done", charge: "stopped", ticket: "skipped" });
  expect(states(booking("FAILED_SEATS_UNAVAILABLE", { paymentRequested: false })))
    .toEqual({ seats: "stopped", card: "skipped", charge: "skipped", ticket: "skipped" });
  expect(states(booking("EXPIRED", { paymentRequested: false })))
    .toEqual({ seats: "stopped", card: "skipped", charge: "skipped", ticket: "skipped" });
});

test("compensating without a refund does not claim a charge", () => {
  expect(states(booking("COMPENSATING")))
    .toEqual({ seats: "stopped", card: "done", charge: "unsure", ticket: "skipped", refund: "todo" });
  expect(textOf(booking("COMPENSATING"), "refund")).toBe("If your card was charged, the full amount comes back.");
});

test("a refund is the server saying money was taken, and says where it is", () => {
  expect(states(booking("COMPENSATING", refundOf("PENDING")))).toMatchObject({ charge: "done", refund: "active" });
  expect(states(booking("REFUND_PENDING"))).toMatchObject({ charge: "done", refund: "active" });
  expect(states(booking("REFUND_PENDING", refundOf("UNKNOWN")))).toMatchObject({ refund: "unsure" });
  expect(states(booking("REFUND_PENDING", refundOf("FAILED_ESCALATED")))).toMatchObject({ refund: "unsure" });
  expect(states(booking("REFUNDED", refundOf("SETTLED")))).toMatchObject({ refund: "done" });
  expect(textOf(booking("REFUNDED", refundOf("SETTLED")), "refund")).toBe("Ledger has sent ₹450 back to your card.");
  // a late settlement can show before the status moves on
  expect(states(booking("EXPIRED", refundOf("REQUESTED")))).toMatchObject({ card: "done", charge: "done", refund: "active" });
});

test("cancelled after paying keeps what happened and adds the refund", () => {
  expect(states(booking("CANCELLATION_PENDING", refundOf("REQUESTED"))))
    .toEqual({ seats: "active", card: "done", charge: "done", ticket: "stopped", refund: "active" });
  expect(states(booking("CANCELLED", refundOf("SETTLED"))))
    .toEqual({ seats: "done", card: "done", charge: "done", ticket: "stopped", refund: "done" });
  expect(states(booking("CANCELLED"))).not.toHaveProperty("refund");
});
