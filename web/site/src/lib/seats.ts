import type { SeatDef, Tier } from "../api/types";

export interface SeatRow { row: string; tier: Tier; seats: SeatDef[] }

const BLOCKS: Record<"standard" | "large", [Tier, number][]> = {
  standard: [["PREMIUM", 2], ["GOLD", 2], ["SILVER", 2]],
  large: [["PREMIUM", 5], ["GOLD", 10], ["SILVER", 10]],
};

/** The seed plan's two screen layouts, 20 seats a row. */
export function layout(name: "standard" | "large"): SeatDef[] {
  let index = 0;
  return BLOCKS[name].flatMap(([tier, rows]) =>
    Array.from({ length: rows }, () => String.fromCharCode(65 + index++)).flatMap((row) =>
      Array.from({ length: 20 }, (_, n) => ({ seatId: `${row}${n + 1}`, row, number: n + 1, tier })),
    ),
  );
}

export function groupRows(seats: readonly SeatDef[]): SeatRow[] {
  const rows = new Map<string, SeatDef[]>();
  for (const seat of seats) rows.set(seat.row, [...(rows.get(seat.row) ?? []), seat]);
  return [...rows.entries()]
    .sort(([a], [b]) => a.length - b.length || a.localeCompare(b))
    .map(([row, list]) => ({ row, tier: list[0].tier, seats: list.sort((a, b) => a.number - b.number) }));
}
