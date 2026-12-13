import { expect, test } from "vitest";
import { rippleDelays } from "./ripple";
import { layout } from "./seats";

const all = layout("standard");

test("delays grow with seat distance and stop at the radius", () => {
  const d = rippleDelays(["C5"], all, 2, 40);
  expect(d.get("C5")).toBe(0);
  expect(d.get("C6")).toBe(40);
  expect(d.get("D6")).toBe(40);
  expect(d.get("A5")).toBe(80);
  expect(d.has("C8")).toBe(false);
});

test("several origins use the nearest one", () => {
  expect(rippleDelays(["A1", "A10"], all, 3, 40).get("A9")).toBe(40);
});
