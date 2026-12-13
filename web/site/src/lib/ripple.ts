import type { SeatDef } from "../api/types";

/** Start delay in ms for every seat within `radius` of a changed seat (Chebyshev distance). */
export function rippleDelays(
  origins: readonly string[], all: readonly SeatDef[], radius = 3, stepMs = 45,
): Map<string, number> {
  const rowIndex = new Map([...new Set(all.map((s) => s.row))]
    .sort((a, b) => a.length - b.length || a.localeCompare(b)).map((row, i) => [row, i]));
  const starts = all.filter((s) => origins.includes(s.seatId));
  const delays = new Map<string, number>();
  for (const seat of all) {
    const distance = Math.min(...starts.map((o) =>
      Math.max(Math.abs(rowIndex.get(o.row)! - rowIndex.get(seat.row)!), Math.abs(o.number - seat.number))));
    if (distance <= radius) delays.set(seat.seatId, distance * stepMs);
  }
  return delays;
}
