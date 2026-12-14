import { describe, expect, it } from "vitest";
import { type AuditItem, bookingOf, searchPath } from "./audit";

const item = (more: Partial<AuditItem>) => ({ producer: "seat-service", aggregateId: "show-1", ...more }) as AuditItem;

describe("audit", () => {
  it("builds the search address, with a page only when asked", () => {
    expect(searchPath("showId", "s1")).toBe("/admin/v1/audit/events?showId=s1");
    expect(searchPath("showId", "s1", 42)).toBe("/admin/v1/audit/events?showId=s1&afterId=42");
  });
  it("finds the booking a row is about", () => {
    expect(bookingOf(item({ payload: { bookingId: "b1" } }))).toBe("b1");
    expect(bookingOf(item({ producer: "booking-service", aggregateId: "b2" }))).toBe("b2");
    expect(bookingOf(item({}))).toBeNull();
  });
});
