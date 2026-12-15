import { expect, test, vi } from "vitest";
import type { Booking, Quote } from "../api/bookings";
import { ApiError } from "../api/http";
import { type CancelView, cancelFlow } from "./cancelFlow";

const quoteOf = (refundPaise: number): Quote =>
  ({ percent: 90, refundPaise, feePaise: 500, cancellable: true, reason: null });
const booking = { bookingId: "b1", status: "CANCELLATION_PENDING" } as Booking;
const refused = (code: string, status = 409) => new ApiError(status, code, {});

function harness(quotes: (Quote | ApiError)[], cancels: (Booking | ApiError)[] = []) {
  const next = <T>(list: (T | ApiError)[]) => async () => {
    const answer = list.shift()!;
    if (answer instanceof ApiError) throw answer;
    return answer;
  };
  const deps = {
    quote: vi.fn(next(quotes)), cancel: vi.fn<(expected: number) => Promise<Booking>>(next(cancels)),
    done: vi.fn(), stale: vi.fn(), signIn: vi.fn(), emit: vi.fn<(view: CancelView) => void>(),
  };
  const flow = cancelFlow(deps);
  return { flow, deps, view: () => deps.emit.mock.lastCall![0] };
}

test("shows the server's quote and cancels for exactly that refund", async () => {
  const h = harness([quoteOf(45_000)], [booking]);
  await h.flow.open();
  expect(h.view()).toEqual({ step: "quoted", quote: quoteOf(45_000), busy: false, note: "" });
  await h.flow.confirm();
  expect(h.deps.cancel).toHaveBeenCalledWith(45_000);
  expect(h.deps.done).toHaveBeenCalledWith(booking);
  expect(h.view()).toEqual({ step: "closed", note: "" });
});

test("a changed quote is read again and never confirmed by itself", async () => {
  const h = harness([quoteOf(45_000), quoteOf(37_500)], [refused("QUOTE_CHANGED")]);
  await h.flow.open();
  await h.flow.confirm();
  expect(h.view()).toEqual({
    step: "quoted", quote: quoteOf(37_500), busy: false,
    note: "The refund changed while you were deciding. Check it again.",
  });
  expect(h.deps.cancel).toHaveBeenCalledTimes(1);
  expect(h.deps.done).not.toHaveBeenCalled();
});

test.each(["quote", "cancel"])("NOT_CANCELLABLE at %s reads the booking again", async (where) => {
  const h = where === "quote"
    ? harness([refused("NOT_CANCELLABLE")])
    : harness([quoteOf(1)], [refused("NOT_CANCELLABLE")]);
  await h.flow.open();
  if (where === "cancel") await h.flow.confirm();
  expect(h.deps.stale).toHaveBeenCalled();
  expect(h.view()).toEqual({ step: "closed", note: "This booking can no longer be cancelled." });
});

test.each([0, 429, 503])("no certain answer (%i) keeps the quote for the same request", async (status) => {
  const h = harness([quoteOf(9)], [new ApiError(status, "X", {}), booking]);
  await h.flow.open();
  await h.flow.confirm();
  expect(h.view()).toMatchObject({ step: "quoted", note: "No answer yet. Confirm again. It will not cancel twice." });
  expect(h.deps.stale).toHaveBeenCalled();
  await h.flow.confirm();
  expect(h.deps.cancel.mock.calls).toEqual([[9], [9]]);
});

test("a quote that cannot be read says so; signed out goes to sign in", async () => {
  const h = harness([refused("UNAVAILABLE", 503), refused("UNAUTHORIZED", 401)]);
  await h.flow.open();
  expect(h.view()).toEqual({ step: "failed", text: "The refund could not be worked out. Try again in a moment." });
  await h.flow.open();
  expect(h.deps.signIn).toHaveBeenCalled();
});

test("two presses send one request", async () => {
  const h = harness([quoteOf(9)], [booking, booking]);
  await h.flow.open();
  await Promise.all([h.flow.confirm(), h.flow.confirm()]);
  expect(h.deps.cancel).toHaveBeenCalledTimes(1);
});

test("an answer that arrives after the panel was closed is dropped", async () => {
  const h = harness([quoteOf(9)]);
  const open = h.flow.open();
  h.flow.close();
  await open;
  expect(h.view()).toEqual({ step: "closed", note: "" });
});

test.each(["quote", "cancel"])("SHOW_CANCELLED at %s says the full amount comes back and reads again", async (where) => {
  const h = where === "quote"
    ? harness([refused("SHOW_CANCELLED")])
    : harness([quoteOf(1)], [refused("SHOW_CANCELLED")]);
  await h.flow.open();
  if (where === "cancel") await h.flow.confirm();
  expect(h.deps.stale).toHaveBeenCalled();
  expect(h.view()).toEqual({
    step: "closed", note: "This show was cancelled. You do not need to cancel: the full amount comes back.",
  });
});
