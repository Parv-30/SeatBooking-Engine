import { afterEach, beforeEach, expect, test, vi } from "vitest";
import type { Booking } from "../api/bookings";
import { ApiError } from "../api/http";
import { type ListView, watchBookings } from "./listWatch";

beforeEach(() => { vi.useFakeTimers(); });
afterEach(() => { vi.useRealTimers(); });

const at = (bookingId: string, status: string) =>
  ({ bookingId, status, paymentRequested: true, refund: null }) as Booking;

function harness(answers: (Booking[] | ApiError)[]) {
  const get = vi.fn(async () => {
    const next = answers.length > 1 ? answers.shift()! : answers[0];
    if (next instanceof ApiError) throw next;
    return next;
  });
  const views: ListView[] = [];
  const watch = watchBookings({ get, emit: (v) => views.push(v) });
  return { watch, get, view: () => views[views.length - 1], tick: (ms = 0) => vi.advanceTimersByTimeAsync(ms) };
}

test("polls every 2 s while a cancel is pending and stops once nothing moves", async () => {
  const h = harness([[at("a", "CANCELLATION_PENDING")], [at("a", "CANCELLED")]]);
  await h.tick();
  await h.tick(2000);
  expect(h.get).toHaveBeenCalledTimes(2);
  await h.tick(60_000);
  expect(h.get).toHaveBeenCalledTimes(2);
});

test("an answer that came with a cancel replaces its row and starts the polling", async () => {
  const h = harness([[at("a", "CONFIRMED"), at("b", "CONFIRMED")]]);
  await h.tick();
  h.watch.set(at("b", "CANCELLATION_PENDING"));
  expect(h.view().bookings?.map((x) => x.status)).toEqual(["CONFIRMED", "CANCELLATION_PENDING"]);
  await h.tick(2000);
  expect(h.get).toHaveBeenCalledTimes(2);
});

test("no answer keeps the list and asks again; signed out stops", async () => {
  const h = harness([[at("a", "CONFIRMED")], new ApiError(0, "UNREACHABLE", {}), new ApiError(401, "UNAUTHORIZED", {})]);
  await h.tick();
  h.watch.check();
  await h.tick();
  expect(h.view()).toMatchObject({ shaky: true, bookings: [{ bookingId: "a" }] });
  await h.tick(5000);
  expect(h.view().error?.status).toBe(401);
  await h.tick(60_000);
  expect(h.get).toHaveBeenCalledTimes(3);
});

test("a stopped watch says nothing more", async () => {
  const h = harness([[at("a", "CANCELLATION_PENDING")]]);
  h.watch.stop();
  await h.tick(10_000);
  expect(h.view()).toBeUndefined();
});

test("a refusal is shown, not asked again for ever, and Try again asks afresh", async () => {
  const h = harness([new ApiError(403, "FORBIDDEN", {}), [at("a", "CONFIRMED")]]);
  await h.tick();
  expect(h.view()).toMatchObject({ shaky: false, error: { status: 403 } });
  await h.tick(60_000);
  expect(h.get).toHaveBeenCalledTimes(1);
  h.watch.check();
  await h.tick();
  expect(h.view().error).toBeUndefined();
  expect(h.view().bookings).toHaveLength(1);
});
