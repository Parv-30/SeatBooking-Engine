import { expect, test } from "vitest";
import { contrast, extractPalette, hexToRgb, hueOf } from "./palette";

const block = (rgb: [number, number, number], count: number) =>
  Array.from({ length: count }, () => [...rgb, 255]).flat();
const image = (...parts: number[][]) => Uint8ClampedArray.from(parts.flat());
const INK = hexToRgb("#151311");

test("takes the dominant saturated colour and a distant second", () => {
  const p = extractPalette(image(block([210, 30, 30], 600), block([30, 160, 60], 300), block([10, 10, 10], 900)));
  expect(hueOf(p.a)).toBeLessThan(20);
  expect(Math.abs(hueOf(p.b) - 135)).toBeLessThan(25);
});

test("never returns violet", () => {
  const p = extractPalette(image(block([130, 30, 200], 800)));
  for (const colour of [p.a, p.b]) expect(hueOf(colour) > 245 && hueOf(colour) < 325).toBe(false);
});

test("falls back to tomato and sky for a grey poster", () => {
  expect(extractPalette(image(block([128, 128, 128], 500)))).toEqual({ a: "#ff5436", b: "#66c7ff" });
});

test("ink on both colours passes AA", () => {
  const p = extractPalette(image(block([20, 40, 160], 800)));
  for (const colour of [p.a, p.b]) expect(contrast(hexToRgb(colour), INK)).toBeGreaterThanOrEqual(4.5);
});
