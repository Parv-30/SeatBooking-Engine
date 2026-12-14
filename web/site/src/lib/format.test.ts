import { afterEach, expect, test, vi } from "vitest";
import { longDay } from "./format";

afterEach(() => vi.useRealTimers());

test.each([
  ["2026-12-14T12:30:00Z", "Today, Monday, 14 December"],
  ["2026-12-15T12:30:00Z", "Tomorrow, Tuesday, 15 December"],
  // further out the weekday must not be said twice
  ["2026-12-16T12:30:00Z", "Wednesday, 16 December"],
])("the day of %s reads %s", (iso, words) => {
  vi.useFakeTimers({ now: Date.parse("2026-12-14T06:00:00Z") });
  expect(longDay(iso, "Asia/Kolkata")).toBe(words);
});
