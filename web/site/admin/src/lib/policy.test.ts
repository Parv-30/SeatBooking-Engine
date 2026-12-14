import { describe, expect, it } from "vitest";
import { toRows, toSlabs } from "./policy";

const seeded = [
  { minSeconds: 172800, inclusive: false, percent: 90 },
  { minSeconds: 43200, inclusive: true, percent: 75 },
  { minSeconds: 14400, inclusive: true, percent: 50 },
];

describe("policy", () => {
  it("turns the stored slabs into hours and back", () => {
    expect(toRows(seeded)[0]).toEqual({ hours: "48", inclusive: false, percent: "90" });
    expect(toSlabs(toRows(seeded))).toEqual(seeded);
  });
  it("refuses what the service would refuse", () => {
    const row = (hours: string, percent: string) => ({ hours, percent, inclusive: true });
    expect(toSlabs([])).toBeNull();
    expect(toSlabs([row("4", "101")])).toBeNull();
    expect(toSlabs([row("4", "")])).toBeNull();
    expect(toSlabs([row("4", "50"), row("12", "75")])).toBeNull();
    expect(toSlabs([row("12", "50"), row("4", "75")])).toBeNull();
    expect(toSlabs([row("0", "10")])).toBeNull();
  });
});
