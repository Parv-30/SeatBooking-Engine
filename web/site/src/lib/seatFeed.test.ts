import { expect, test } from "vitest";
import { apply, expire, fromSnapshot } from "./seatFeed";

const map = fromSnapshot({ showVersion: 1, feedVersion: 5, seats: [{ seatId: "A1", state: "AVAILABLE" }] });

test("applies the next version", () => {
  const r = apply(map, { feedVersion: 6, seatId: "A1", state: "HELD" });
  expect(r.resync).toBe(false);
  expect(r.map.feedVersion).toBe(6);
  expect(r.map.seats.get("A1")).toEqual({ state: "HELD", expiresAt: undefined });
});

test.each([
  ["a gap", { feedVersion: 8, seatId: "A1", state: "HELD" as const }],
  ["a duplicate", { feedVersion: 5, seatId: "A1", state: "HELD" as const }],
  ["a decrease", { feedVersion: 1, seatId: "A1", state: "HELD" as const }],
  ["a resync message", { feedVersion: 6, resync: true }],
  ["the hub's own resync", { feedVersion: 0, resync: true }],
])("asks for a new snapshot on %s", (_, message) => {
  expect(apply(map, message).resync).toBe(true);
});

test("ignores what the snapshot already holds while draining the buffer", () => {
  const r = apply(map, { feedVersion: 4, seatId: "A1", state: "HELD" }, true);
  expect(r).toEqual({ map, resync: false });
});

test("a hold that ran out is free again, without a message", () => {
  const held = fromSnapshot({ showVersion: 1, feedVersion: 1, seats: [
    { seatId: "A1", state: "HELD", expiresAt: "2026-12-14T10:00:00Z" },
    { seatId: "A2", state: "HELD", expiresAt: "2026-12-14T10:05:00Z" },
    { seatId: "A3", state: "CONFIRMED" },
  ] });
  const after = expire(held, Date.parse("2026-12-14T10:01:00Z"));
  expect([...after.seats.values()].map((s) => s.state)).toEqual(["AVAILABLE", "HELD", "CONFIRMED"]);
  expect(expire(after, Date.parse("2026-12-14T10:02:00Z"))).toBe(after);
});
