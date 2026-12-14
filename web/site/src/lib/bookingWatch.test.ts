import { afterEach, beforeEach, expect, test, vi } from "vitest";
import type { Booking } from "../api/bookings";
import { ApiError } from "../api/http";
import { type BookingView, watchBooking } from "./bookingWatch";

beforeEach(() => { vi.useFakeTimers(); vi.setSystemTime(0); });
afterEach(() => { vi.useRealTimers(); });

const at = (status: string, paymentRequested = false) => ({ status, paymentRequested }) as Booking;

function harness(answers: (Booking | ApiError)[]) {
  const get = vi.fn(async () => {
    const next = answers.length > 1 ? answers.shift()! : answers[0];
    if (next instanceof ApiError) throw next;
    return next;
  });
  const views: BookingView[] = [];
  const watch = watchBooking({ get, emit: (v) => views.push(v) });
  return { watch, get, view: () => views[views.length - 1], tick: (ms = 0) => vi.advanceTimersByTimeAsync(ms) };
}

test("asks every 1.5 s while moving, every 5 s after a minute, and stops when it is over", async () => {
  const h = harness([at("AWAITING_PAYMENT", true)]);
  await h.tick();
  await h.tick(1500);
  expect(h.get).toHaveBeenCalledTimes(2);
  await h.tick(58_500);
  const before = h.get.mock.calls.length;
  await h.tick(4999);
  expect(h.get).toHaveBeenCalledTimes(before);
  await h.tick(1);
  expect(h.get).toHaveBeenCalledTimes(before + 1);
  h.watch.set(at("CONFIRMED", true));
  await h.tick(60_000);
  expect(h.get).toHaveBeenCalledTimes(before + 1);
});

test("no answer keeps the booking on screen and asks again", async () => {
  const h = harness([at("CONFIRMING_SEATS", true), new ApiError(0, "UNREACHABLE", {}), at("CONFIRMED", true)]);
  await h.tick();
  await h.tick(1500);
  expect(h.view()).toMatchObject({ booking: { status: "CONFIRMING_SEATS" }, shaky: true });
  expect(h.view().error).toBeUndefined();
  await h.tick(5000);
  expect(h.view()).toMatchObject({ booking: { status: "CONFIRMED" }, shaky: false });
});

test("a booking that is not there is an error, and the asking ends", async () => {
  const h = harness([new ApiError(404, "BOOKING_NOT_FOUND", {})]);
  await h.tick();
  expect(h.view().error?.code).toBe("BOOKING_NOT_FOUND");
  await h.tick(60_000);
  expect(h.get).toHaveBeenCalledTimes(1);
});

test("an answer that was on its way when a newer one arrived is dropped", async () => {
  let release!: (b: Booking) => void;
  const views: BookingView[] = [];
  const watch = watchBooking({ get: () => new Promise<Booking>((done) => { release = done; }), emit: (v) => views.push(v) });
  watch.set(at("AWAITING_PAYMENT", true));
  release(at("AWAITING_PAYMENT", false));
  await vi.advanceTimersByTimeAsync(0);
  expect(views.at(-1)?.booking?.paymentRequested).toBe(true);
  watch.stop();
});

test("check asks now; stop ends it", async () => {
  const h = harness([at("AWAITING_PAYMENT")]);
  await h.tick();
  h.watch.check();
  await h.tick();
  expect(h.get).toHaveBeenCalledTimes(2);
  h.watch.stop();
  await h.tick(60_000);
  expect(h.get).toHaveBeenCalledTimes(2);
});
