import { expect, test } from "vitest";
import { ApiError } from "../api/http";
import type { Movie, Show } from "../api/types";
import { browseParams, byVenue, dateIn, facetsOf, fairDay, nextDates, orSample } from "./listing";

const show = (over: Partial<Show>): Show => ({
  showId: "s", showVersion: 1, movieId: "m", movieTitle: "T", venueId: "v", venueName: "V", city: "Delhi",
  venueTz: "Asia/Kolkata", screenName: "Screen 1", startsAt: "2026-12-13T04:30:00Z", hot: false, currency: "INR",
  minPricePaise: 1, maxPricePaise: 2, ...over,
});

test("samples only when nothing answers", async () => {
  await expect(orSample(async () => 1, () => 2)).resolves.toEqual({ value: 1, sample: false });
  await expect(orSample(async () => { throw new ApiError(0, "UNREACHABLE", {}); }, () => 2))
    .resolves.toEqual({ value: 2, sample: true });
  await expect(orSample(async () => { throw new ApiError(503, "UNAVAILABLE", {}); }, () => 2))
    .rejects.toMatchObject({ status: 503 });
  await expect(orSample(async () => { throw new Error("bug"); }, () => 2)).rejects.toThrow("bug");
});

test("the date is the venue's, not UTC's", () => {
  expect(dateIn("Asia/Kolkata", "2026-12-13T20:00:00Z")).toBe("2026-12-14");
});

test("seven dates from today, across a month end", () => {
  const dates = nextDates(7, new Date("2026-12-29T12:00:00Z"));
  expect(dates).toHaveLength(7);
  expect(dates[0]).toBe("2026-12-29");
  expect(dates[6]).toBe("2027-01-04");
});

test("groups shows by venue, earliest first", () => {
  const rows = byVenue([
    show({ showId: "2", venueId: "b", venueName: "Beta", startsAt: "2026-12-13T09:00:00Z" }),
    show({ showId: "3", venueId: "a", venueName: "Alpha" }),
    show({ showId: "1", venueId: "b", venueName: "Beta" }),
  ]);
  expect(rows.map((r) => [r.venueName, r.shows.map((s) => s.showId)])).toEqual([["Alpha", ["3"]], ["Beta", ["1", "2"]]]);
});

test("the board takes the first day with enough times, or else the first day there is", () => {
  const on = (day: number, n: number) => Array.from({ length: n }, (_, i) =>
    show({ showId: `${day}.${i}`, startsAt: `2026-12-${day}T04:30:00Z` }));
  expect(fairDay([...on(13, 2), ...on(14, 6)], 6).map((s) => s.showId)[0]).toBe("14.0");
  expect(fairDay([...on(13, 2), ...on(14, 3)], 6)).toHaveLength(2);
  expect(fairDay([], 6)).toEqual([]);
});

test("only known, non-empty filters reach the API", () => {
  const url = new URLSearchParams("q=salt&city=&genre=Drama&language=en&date=2026-12-14&utm=x");
  expect(browseParams(url, 2).toString()).toBe("q=salt&genre=Drama&language=en&date=2026-12-14&page=2&size=24");
  expect(browseParams(new URLSearchParams(`q=${"a".repeat(200)}&date=soon`), 0).toString())
    .toBe(`q=${"a".repeat(100)}&page=0&size=24`);
});

test("pills come from the results and keep the chosen one", () => {
  const movie = (language: string, genres: string[]) => ({ language, genres }) as Movie;
  expect(facetsOf([movie("hi", ["Drama", "Comedy"]), movie("en", ["Drama"])], "Horror", null))
    .toEqual({ genres: ["Comedy", "Drama", "Horror"], languages: ["en", "hi"] });
});

test("a production build never shows samples", async () => {
  await expect(orSample(async () => { throw new ApiError(0, "UNREACHABLE", {}); }, () => 2, false))
    .rejects.toMatchObject({ code: "UNREACHABLE" });
});
