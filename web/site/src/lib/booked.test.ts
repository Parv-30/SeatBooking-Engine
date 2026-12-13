import { expect, test } from "vitest";
import { askingHold, bookedHold, clearBooked, loadHold, saveHold, type StoredHold, unaskedHold } from "./holding";

const memory = () => {
  const items = new Map<string, string>();
  return {
    getItem: (k: string) => items.get(k) ?? null, setItem: (k: string, v: string) => void items.set(k, v),
    removeItem: (k: string) => void items.delete(k),
  } as Storage;
};
const minutes = (n: number) => new Date(n * 60_000).toISOString();
const hold: StoredHold = {
  holdId: "h", seatIds: ["A1"], fencing: { generation: 1, counter: 1 }, owner: "asha", showVersion: 3, expiresAt: minutes(5),
};

test("asking for the booking keeps the hold past its own expiry, so the same request can be made again", () => {
  const asked = askingHold(hold, 4 * 60_000);
  expect(asked).toMatchObject({ asked: true, showVersion: 3, expiresAt: minutes(14), heldUntil: minutes(5) });
  expect(askingHold(asked, 6 * 60_000)).toMatchObject({ expiresAt: minutes(16), heldUntil: minutes(5) });
});

test("a definite refusal gives the hold its real time back", () => {
  expect(unaskedHold(askingHold(hold, 4 * 60_000))).toEqual({ ...hold, asked: false });
  expect(unaskedHold(hold)).toEqual({ ...hold, asked: false });
});

test("a booked hold lasts as long as the reservation and names its booking", () => {
  expect(bookedHold(askingHold(hold, 0), "b1", minutes(10)))
    .toMatchObject({ bookingId: "b1", asked: false, expiresAt: minutes(10) });
  expect(bookedHold(askingHold(hold, 0), "b1", null).expiresAt).toBe(minutes(10));
});

test("only the booking that took the hold can clear it", () => {
  const store = memory();
  saveHold("s", bookedHold(hold, "b1", minutes(10)), store);
  clearBooked("s", "other", store);
  expect(loadHold("s", "asha", 0, store)?.bookingId).toBe("b1");
  clearBooked("s", "b1", store);
  expect(loadHold("s", "asha", 0, store)).toBeNull();
});
