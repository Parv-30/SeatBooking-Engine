import { afterEach, expect, test, vi } from "vitest";
import { cancel, createBooking, listBookings, pay } from "./bookings";

afterEach(() => vi.unstubAllGlobals());

function sent() {
  const fetch = vi.fn(async () => new Response("{}", { status: 200 }));
  vi.stubGlobal("fetch", fetch);
  return () => (fetch.mock.calls as unknown as [string, RequestInit][]).map(([url, init]) => ({
    path: new URL(url).pathname, key: (init.headers as Record<string, string>)["Idempotency-Key"],
    body: JSON.parse((init.body as string | undefined) ?? "null") as unknown,
  }));
}

test("create sends the hold and nothing else, keyed by the hold", async () => {
  const calls = sent();
  // what the picker stores has more in it than Booking accepts: an unknown field is a 400
  const stored = {
    holdId: "h1", seatIds: ["A1", "A2"], fencing: { generation: 1, counter: 7, extra: 1 },
    expiresAt: "x", owner: "asha", showVersion: 3, asked: true,
  };
  await createBooking("t", "show-1", 3, stored);
  await createBooking("t", "show-1", 3, stored);
  expect(calls()[0]).toEqual({
    path: "/v1/bookings", key: "create-h1",
    body: { showId: "show-1", showVersion: 3, holdId: "h1", fencing: { generation: 1, counter: 7 }, seatIds: ["A1", "A2"] },
  });
  expect(calls()[1]).toEqual(calls()[0]);
});

test("pay and cancel are keyed by the booking, so a reload reuses the key", async () => {
  const calls = sent();
  await pay("t", "b1", "tok_abcdef0123");
  await cancel("t", "b1", 900);
  expect(calls()).toEqual([
    { path: "/v1/bookings/b1/pay", key: "pay-b1", body: { cardToken: "tok_abcdef0123" } },
    { path: "/v1/bookings/b1/cancel", key: "cancel-b1", body: { expectedRefundPaise: 900 } },
  ]);
});

test("the list asks for as many as Booking gives at once", async () => {
  const fetch = vi.fn(async () => new Response("[]", { status: 200 }));
  vi.stubGlobal("fetch", fetch);
  await listBookings("t");
  expect((fetch.mock.calls as unknown as [string][])[0][0]).toContain("/v1/bookings?limit=100");
});
