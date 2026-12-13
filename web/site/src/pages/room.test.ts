import { expect, test } from "vitest";
import { emptyRoom, lostSeats, roomReducer, type Room } from "./room";

const pick = (room: Room, ...ids: string[]) => ids.reduce((r, seatId) => roomReducer(r, { type: "toggle", seatId }), room);

test("picks and unpicks, six at most", () => {
  let room = pick(emptyRoom(null), "A1", "A2", "A1");
  expect(room.selected).toEqual(["A2"]);
  room = pick(room, "A3", "A4", "A5", "A6", "A7", "A8");
  expect(room.selected).toHaveLength(6);
  expect(room.note?.text).toBe("You can hold 6 seats.");
});

test("held seats cannot be changed, and a restored hold selects its seats", () => {
  const hold = { holdId: "h", expiresAt: "x", seatIds: ["B1"], fencing: { generation: 1, counter: 1 }, owner: "u" };
  const room = pick(emptyRoom(hold), "B2");
  expect(room.selected).toEqual(["B1"]);
  expect(room.note?.text).toBe("Release your seats to change them.");
});

test("a chosen seat someone else took is noticed, unless it may be your own request", () => {
  const states = new Map([["A1", "HELD"], ["A2", "AVAILABLE"]] as const);
  let room = pick(emptyRoom(null), "A1", "A2");
  expect(lostSeats(room, states)).toEqual(["A1"]);
  expect(lostSeats(roomReducer(room, { type: "asking", seatIds: ["A1", "A2"] }), states)).toEqual([]);
  room = roomReducer(room, { type: "taken", seatIds: ["A1"] });
  expect(room.selected).toEqual(["A2"]);
  expect(room.note?.text).toBe("Someone took A1 first. Pick another seat.");
});

test("an answer ends the asking", () => {
  const hold = { holdId: "h", expiresAt: "x", seatIds: ["A1"], fencing: { generation: 1, counter: 1 }, owner: "u" };
  const asking = roomReducer(pick(emptyRoom(null), "A1"), { type: "asking", seatIds: ["A1"] });
  expect(asking.busy).toBe(true);
  const held = roomReducer(asking, { type: "held", hold });
  expect(held).toMatchObject({ busy: false, pending: [], hold, note: null });
  // no answer: the request may have worked, so the seats are still treated as possibly yours
  const unsure = roomReducer(asking, { type: "failed", text: "busy", settled: false });
  expect(unsure).toMatchObject({ busy: false, pending: ["A1"] });
  expect(roomReducer(asking, { type: "failed", text: "no", settled: true }).pending).toEqual([]);
  expect(roomReducer(held, { type: "gone", text: "Your hold ran out." })).toMatchObject({ hold: null, selected: [] });
});

test("seats that went to a booking say so", () => {
  const hold = {
    holdId: "h", expiresAt: "x", seatIds: ["B1"], fencing: { generation: 1, counter: 1 }, owner: "u", bookingId: "b",
  };
  expect(pick(emptyRoom(hold), "B2").note?.text).toBe("These seats are reserved for your booking.");
});
