import { expect, it } from "vitest";

const site = import.meta.glob<string>("../../src/**/*.{ts,tsx}", { query: "?raw", import: "default", eager: true });

it("the site neither links to the console nor imports it", () => {
  expect(Object.keys(site).length).toBeGreaterThan(20);
  expect(Object.entries(site).filter(([, code]) => code.includes("/admin") || code.includes("seatflow-admin")).map(([file]) => file)).toEqual([]);
});
