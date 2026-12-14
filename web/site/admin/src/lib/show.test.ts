import { describe, expect, it } from "vitest";
import { toPaise, zonedIso } from "./show";

describe("show", () => {
  it("reads a time as the venue's clock", () => {
    expect(zonedIso("2027-01-05T18:00", "Asia/Kolkata")).toBe("2027-01-05T12:30:00.000Z");
    expect(zonedIso("2027-01-05T18:00", "UTC")).toBe("2027-01-05T18:00:00.000Z");
  });
  it("turns rupees into whole paise or nothing", () => {
    expect(toPaise("250")).toBe(25000);
    expect(toPaise("250.50")).toBe(25050);
    expect(toPaise("")).toBeNull();
    expect(toPaise("-1")).toBeNull();
    expect(toPaise("1.234")).toBeNull();
  });
});
