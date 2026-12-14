import { expect, test } from "vitest";
import { ApiError } from "../api/http";
import {
  attemptFor, clearHold, holdFailure, loadAdmission, loadHold, saveAdmission, saveHold, type StoredHold,
} from "./holding";

function memory(): Storage {
  const items = new Map<string, string>();
  return {
    getItem: (k) => items.get(k) ?? null, setItem: (k, v) => { items.set(k, v); }, removeItem: (k) => { items.delete(k); },
    clear: () => items.clear(), key: (i) => [...items.keys()][i] ?? null, get length() { return items.size; },
  };
}

const now = Date.parse("2026-12-14T10:00:00Z");
const hold: StoredHold = {
  holdId: "h", expiresAt: "2026-12-14T10:05:00Z", seatIds: ["A1"], fencing: { generation: 1, counter: 2 }, owner: "u1",
};

test("a hold is restored until it expires, for the person who made it", () => {
  const store = memory();
  saveHold("s", hold, store);
  expect(loadHold("s", "u1", now, store)).toEqual(hold);
  expect(loadHold("other", "u1", now, store)).toBeNull();
  expect(loadHold("s", "u2", now, store)).toBeNull();
  saveHold("s", hold, store);
  expect(loadHold("s", "u1", now + 300_000, store)).toBeNull();
  expect(store.length).toBe(0);
  saveHold("s", hold, store);
  clearHold("s", store);
  expect(loadHold("s", "u1", now, store)).toBeNull();
});

test("something unreadable in storage is thrown away", () => {
  const store = memory();
  store.setItem("seatflow.hold.s", "{");
  expect(loadHold("s", "u1", now, store)).toBeNull();
  expect(store.length).toBe(0);
});

test("an admission is used until it expires, and just after arriving even if this clock runs ahead", () => {
  const store = memory();
  saveAdmission("s", { admissionToken: "t", expiresAt: "2026-12-14T10:10:00Z", owner: "u1" }, now, store);
  expect(loadAdmission("s", "u1", now + 60_000, store)).toBe("t");
  expect(loadAdmission("s", "u2", now, store)).toBeNull();
  saveAdmission("s", { admissionToken: "t", expiresAt: "2026-12-14T10:10:00Z", owner: "u1" }, now + 3_600_000, store);
  expect(loadAdmission("s", "u1", now + 3_600_000, store)).toBe("t");
  expect(loadAdmission("s", "u1", now + 3_700_000, store)).toBeNull();
});

test("one idempotency key for one selection, kept for a retry", () => {
  let n = 0;
  const key = () => `k${++n}`;
  const first = attemptFor(null, ["A2", "A1"], 1, key);
  expect(attemptFor(first, ["A1", "A2"], 1, key)).toBe(first);
  expect(attemptFor(first, ["A1"], 1, key).key).toBe("k2");
  expect(attemptFor(first, ["A1", "A2"], 2, key).key).toBe("k3");
});

const failure = (status: number, code: string, body: Record<string, unknown> = {}) =>
  holdFailure(new ApiError(status, code, body));

test.each([
  [409, "SEAT_ALREADY_HELD", "taken", "Someone took C4 and C5 first. Pick another seat."],
  [409, "ACTIVE_HOLD_EXISTS", "stay", "You already hold seats for this show. They free up within 5 minutes."],
  [403, "ADMISSION_REQUIRED", "queue", ""],
  [403, "ADMISSION_INVALID", "queue", ""],
  [409, "SHOW_VERSION_MISMATCH", "refetch", "This show changed. Check your seats."],
  [409, "SHOW_NOT_BOOKABLE", "closed", "Booking for this show has closed."],
  [429, "TOO_MANY_REQUESTS", "stay", "The box office is busy. Try again in a moment."],
  [503, "GENERATION_RECOVERING", "stay", "The box office is busy. Try again in a moment."],
  [0, "UNREACHABLE", "stay", "The box office is busy. Try again in a moment."],
  [500, "INTERNAL", "stay", "That did not work. Try again in a moment."],
])("%s %s", (status, code, then, text) => {
  expect(failure(status, code, { seatIds: ["C4", "C5"] })).toMatchObject({ then, text });
});

test("only a definite answer ends the attempt", () => {
  expect(failure(409, "SEAT_ALREADY_HELD").settled).toBe(true);
  expect(failure(0, "UNREACHABLE").settled).toBe(false);
  expect(failure(503, "REDIS_UNAVAILABLE").settled).toBe(false);
  expect(failure(409, "IDEMPOTENCY_IN_PROGRESS").settled).toBe(false);
});
