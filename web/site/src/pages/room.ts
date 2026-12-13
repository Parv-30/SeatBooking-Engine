/* What is on the seat map: your picks, your hold and, in the prototype, other people's. */
import type { SeatState, ShowDetail } from "../api/types";

export interface Room {
  states: ReadonlyMap<string, SeatState>;
  selected: readonly string[];
  changed: readonly string[];
  heldUntil: number | null;
  note: { id: number; text: string } | null;
}

export type RoomAction =
  | { type: "toggle"; seatId: string }
  | { type: "others"; dice: number[] }
  | { type: "hold"; until: number }
  | { type: "release" }
  | { type: "expired" }
  | { type: "hush"; id: number };

const say = (room: Room, text: string) => ({ id: (room.note?.id ?? 0) + 1, text });

/** A house that looks lived in, the same every time for one show. */
export function initialRoom(detail: ShowDetail): Room {
  let seed = [...detail.show.showId].reduce((h, c) => Math.imul(h ^ c.charCodeAt(0), 16777619) >>> 0, 2166136261);
  const roll = () => {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    return seed / 4294967296;
  };
  const states = new Map<string, SeatState>(detail.seats.map((s) => [s.seatId, "AVAILABLE"]));
  detail.seats.forEach((seat, i) => {
    const chance = roll();
    if (chance < 0.085) {
      // people come in pairs
      states.set(seat.seatId, "CONFIRMED");
      const beside = detail.seats[i + 1];
      if (beside?.row === seat.row) states.set(beside.seatId, "CONFIRMED");
    } else if (chance > 0.965) states.set(seat.seatId, "HELD");
  });
  return { states, selected: [], changed: [], heldUntil: null, note: null };
}

function others(room: Room, dice: number[]): Room {
  const mine = new Set(room.heldUntil === null ? [] : room.selected);
  const states = new Map(room.states);
  const pick = (pool: string[], count: number, from: number) =>
    Array.from({ length: Math.min(count, pool.length) }, (_, i) => pool.splice(Math.floor(dice[from + i] * pool.length), 1)[0]);

  const free = [...states].filter(([id, s]) => s === "AVAILABLE" && !mine.has(id)).map(([id]) => id);
  const taken = pick(free, 1 + Math.floor(dice[0] * 3), 1);
  taken.forEach((id) => states.set(id, "HELD"));
  // some of them give up again, so the room never fills
  const holding = [...room.states].filter(([, s]) => s === "HELD").map(([id]) => id);
  const freed = holding.length > states.size * 0.1 ? pick(holding, 3, 4) : [];
  freed.forEach((id) => states.set(id, "AVAILABLE"));

  const lost = room.selected.filter((id) => taken.includes(id));
  return {
    ...room,
    states,
    changed: [...taken, ...freed],
    selected: room.selected.filter((id) => !taken.includes(id)),
    note: lost.length ? say(room, `Someone took ${lost.join(" and ")} first. Pick another seat.`) : room.note,
  };
}

export function roomReducer(room: Room, action: RoomAction): Room {
  switch (action.type) {
    case "toggle":
      if (room.heldUntil !== null) return { ...room, note: say(room, "Release your seats to change them.") };
      if (room.selected.includes(action.seatId)) {
        return { ...room, selected: room.selected.filter((id) => id !== action.seatId) };
      }
      if (room.selected.length >= 6) return { ...room, note: say(room, "You can hold 6 seats.") };
      return { ...room, selected: [...room.selected, action.seatId] };
    case "others":
      return others(room, action.dice);
    case "hold":
      return { ...room, heldUntil: action.until, note: null };
    case "release":
      return { ...room, heldUntil: null };
    case "expired":
      return { ...room, heldUntil: null, selected: [], note: say(room, "Your hold ran out. Choose your seats again.") };
    case "hush":
      return room.note?.id === action.id ? { ...room, note: null } : room;
  }
}
