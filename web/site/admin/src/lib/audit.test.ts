import { describe, expect, it } from "vitest";
import { type AuditItem, bookingOf, pasteProblem, recentPath, searchPath, showLabel } from "./audit";

const item = (more: Partial<AuditItem>) => ({ producer: "seat-service", aggregateId: "show-1", ...more }) as AuditItem;

describe("audit", () => {
  it("builds the search address, with a page only when asked", () => {
    expect(searchPath("showId", "s1")).toBe("/admin/v1/audit/events?showId=s1");
    expect(searchPath("showId", "s1", 42)).toBe("/admin/v1/audit/events?showId=s1&afterId=42");
  });
  it("asks for a recent list, and for a customer by one of their bookings", () => {
    expect(recentPath("booking")).toBe("/admin/v1/audit/recent?by=booking");
    expect(searchPath("customerOfBooking", "b1")).toBe("/admin/v1/audit/events?customerOfBooking=b1");
  });
  it("takes an id and says what to paste otherwise", () => {
    const id = "B0000000-0000-4000-8000-000000000001";
    for (const filter of ["bookingId", "showId", "userId", "correlationId"] as const) expect(pasteProblem(filter, id)).toBeNull();
    expect(pasteProblem("bookingId", "Dune")).toMatch(/booking id/);
    expect(pasteProblem("userId", "customer1")).toMatch(/customer id/);
    expect(pasteProblem("showId", "")).toMatch(/show/);
    // a request id is whatever the caller sent, not always a UUID
    expect(pasteProblem("correlationId", "sweep-42")).toBeNull();
    expect(pasteProblem("correlationId", "two words")).toMatch(/request id/);
  });
  it("names a show by film, place and time", () => {
    expect(showLabel({ movieTitle: "Dune", venueName: "Orion", screenName: "Screen 1", startsAt: "2026-12-14T13:30:00Z" }))
      .toMatch(/^Dune, Orion Screen 1, .*14 Dec.*7:00/);
  });
  it("finds the booking a row is about", () => {
    expect(bookingOf(item({ payload: { bookingId: "b1" } }))).toBe("b1");
    expect(bookingOf(item({ producer: "booking-service", aggregateId: "b2" }))).toBe("b2");
    expect(bookingOf(item({}))).toBeNull();
  });
});
