import { expect, test } from "vitest";
import { groupRows, layout } from "./seats";

test("builds the standard layout the way Catalog seeds it", () => {
  const seats = layout("standard");
  expect(seats).toHaveLength(120);
  expect(seats[0]).toEqual({ seatId: "A1", row: "A", number: 1, tier: "PREMIUM" });
  expect(seats.at(-1)).toEqual({ seatId: "F20", row: "F", number: 20, tier: "SILVER" });
});

test("groups rows front to back with seats in number order", () => {
  const rows = groupRows([...layout("standard")].reverse());
  expect(rows.map((r) => r.row)).toEqual(["A", "B", "C", "D", "E", "F"]);
  expect(rows[0].seats.map((s) => s.number).slice(0, 3)).toEqual([1, 2, 3]);
});
