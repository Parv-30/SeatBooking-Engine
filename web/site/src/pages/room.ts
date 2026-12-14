/* What you have picked on the seat map and what the box office has made of it. */
import type { SeatState } from "../api/types";
import { type StoredHold, takenText } from "../lib/holding";

export interface Room {
  selected: readonly string[];
  /** Seats asked for whose answer is not in: they may already be yours. */
  pending: readonly string[];
  busy: boolean;
  hold: StoredHold | null;
  note: { id: number; text: string } | null;
}

export type RoomAction =
  | { type: "toggle"; seatId: string }
  | { type: "taken"; seatIds: readonly string[] }
  | { type: "asking"; seatIds: readonly string[] }
  | { type: "held"; hold: StoredHold }
  | { type: "failed"; text: string; settled: boolean }
  | { type: "working" }
  | { type: "extended"; hold: StoredHold }
  | { type: "gone"; text?: string }
  | { type: "say"; text: string }
  | { type: "hush"; id: number };

export const emptyRoom = (hold: StoredHold | null): Room =>
  ({ selected: hold?.seatIds ?? [], pending: [], busy: false, hold, note: null });

const say = (room: Room, text: string) => ({ id: (room.note?.id ?? 0) + 1, text });

/** Chosen seats that are no longer free. */
export function lostSeats(room: Room, states: ReadonlyMap<string, SeatState>): string[] {
  if (room.hold || room.busy) return [];
  return room.selected.filter((id) => (states.get(id) ?? "AVAILABLE") !== "AVAILABLE" && !room.pending.includes(id));
}

export function roomReducer(room: Room, action: RoomAction): Room {
  switch (action.type) {
    case "toggle":
      if (room.busy) return room;
      if (room.hold) {
        const why = room.hold.bookingId || room.hold.asked
          ? "These seats are reserved for your booking." : "Release your seats to change them.";
        return { ...room, note: say(room, why) };
      }
      if (room.selected.includes(action.seatId)) {
        return { ...room, selected: room.selected.filter((id) => id !== action.seatId) };
      }
      if (room.selected.length >= 6) return { ...room, note: say(room, "You can hold 6 seats.") };
      return { ...room, selected: [...room.selected, action.seatId] };
    case "taken":
      return {
        ...room,
        selected: room.selected.filter((id) => !action.seatIds.includes(id)),
        pending: room.pending.filter((id) => !action.seatIds.includes(id)),
        note: say(room, takenText(action.seatIds)),
      };
    case "asking":
      return { ...room, busy: true, pending: action.seatIds, note: null };
    case "held":
      return { ...room, busy: false, pending: [], hold: action.hold, selected: action.hold.seatIds, note: null };
    case "failed":
      return {
        ...room, busy: false, pending: action.settled ? [] : room.pending,
        note: action.text ? say(room, action.text) : room.note,
      };
    case "working":
      return { ...room, busy: true, note: null };
    case "extended":
      return { ...room, busy: false, hold: action.hold };
    case "gone":
      return { ...room, busy: false, pending: [], hold: null, selected: [], note: action.text ? say(room, action.text) : null };
    case "say":
      return { ...room, busy: false, note: say(room, action.text) };
    case "hush":
      return room.note?.id === action.id ? { ...room, note: null } : room;
  }
}
