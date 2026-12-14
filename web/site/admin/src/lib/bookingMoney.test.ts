import { expect, it } from "vitest";
import { type BookingMoney, verdict } from "./bookingMoney";

const answer = (states: string[], theirs: "FOUND" | "NONE" | "UNAVAILABLE" = "FOUND", entries = "COMPLETE"): BookingMoney => ({
  bookingId: "b",
  seatflow: { payment: null, refund: null },
  provider: { payment: { state: theirs, record: null }, refund: { state: "NONE", record: null }, entries: { state: entries as "COMPLETE", items: [] } },
  checks: states.map((result) => ({ subject: "CHARGE", result: result as "MATCH", seatflowPaise: 1, providerPaise: 1 })),
});

it("says they match only when every check does", () => {
  expect(verdict(answer(["MATCH", "MATCH"])).title).toBe("The two records match");
});

it("puts a mismatch before anything unread or unfinished", () => {
  expect(verdict(answer(["MATCH", "UNKNOWN", "PENDING", "MISMATCH"])).title).toBe("The two records do not match");
});

it("does not guess when the provider was not read", () => {
  expect(verdict(answer(["MATCH", "UNKNOWN"])).title).toBe("Provider unavailable");
  expect(verdict(answer([], "UNAVAILABLE", "UNAVAILABLE")).title).toBe("Provider unavailable");
  expect(verdict(answer(["MATCH", "UNKNOWN"], "FOUND", "PARTIAL")).title).toBe("Not all Ledger entries were read");
});

it("says when something is still moving, and when there is nothing", () => {
  expect(verdict(answer(["MATCH", "PENDING"])).title).toBe("Not settled yet");
  expect(verdict(answer([], "NONE")).title).toBe("No money records on either side");
});
