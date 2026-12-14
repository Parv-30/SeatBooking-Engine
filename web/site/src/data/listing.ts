/* Pure rules for what the listing pages ask for and how they arrange it. */
import { ApiError } from "../api/http";
import type { Movie, Show } from "../api/types";

export interface Sourced<T> { value: T; sample: boolean }

/**
 * The sample catalogue stands in only under the dev server and only when nothing answers; a refusal or an error is shown
 * as one, and a production build never shows made-up films.
 */
export async function orSample<T>(
  live: () => Promise<T>, sample: () => T | Promise<T>, allowed: boolean = import.meta.env.DEV,
): Promise<Sourced<T>> {
  try {
    return { value: await live(), sample: false };
  } catch (error) {
    if (allowed && error instanceof ApiError && error.code === "UNREACHABLE") return { value: await sample(), sample: true };
    throw error;
  }
}

/** Where the seeded venues are; used to decide what "today" means before any show is loaded. */
export const HOME_ZONE = "Asia/Kolkata";

export const dateIn = (zone: string, iso: string | Date) =>
  new Intl.DateTimeFormat("en-CA", { timeZone: zone }).format(new Date(iso));

/** `count` ISO dates starting today. */
export function nextDates(count: number, now = new Date()): string[] {
  const first = new Date(`${dateIn(HOME_ZONE, now)}T12:00:00Z`);
  return Array.from({ length: count }, (_, i) => new Date(first.getTime() + i * 86_400_000).toISOString().slice(0, 10));
}

export interface VenueRow { venueId: string; venueName: string; city: string; shows: Show[] }

const earliest = (a: Show, b: Show) => Date.parse(a.startsAt) - Date.parse(b.startsAt);

export function byVenue(shows: readonly Show[]): VenueRow[] {
  const rows = new Map<string, VenueRow>();
  for (const show of [...shows].sort(earliest)) {
    let row = rows.get(show.venueId);
    if (!row) {
      row = { venueId: show.venueId, venueName: show.venueName, city: show.city, shows: [] };
      rows.set(show.venueId, row);
    }
    row.shows.push(show);
  }
  return [...rows.values()].sort((a, b) => a.venueName.localeCompare(b.venueName));
}

/** The shows of the first day that still offers at least `enough` times, else of the first day. */
export function fairDay(shows: readonly Show[], enough: number): Show[] {
  const days = new Map<string, Show[]>();
  for (const show of [...shows].sort(earliest)) {
    const day = dateIn(show.venueTz, show.startsAt);
    days.set(day, [...(days.get(day) ?? []), show]);
  }
  const all = [...days.values()];
  return all.find((day) => day.length >= enough) ?? all[0] ?? [];
}

export const PAGE_SIZE = 24;
export const FILTERS = ["q", "city", "genre", "language", "date"] as const;

/** The address bar's filters as a Catalog query. Anything Catalog would refuse is left out or cut. */
export function browseParams(url: URLSearchParams, page: number): URLSearchParams {
  const params = new URLSearchParams();
  for (const name of FILTERS) {
    const value = url.get(name)?.slice(0, 100);
    if (value && (name !== "date" || /^\d{4}-\d{2}-\d{2}$/.test(value))) params.set(name, value);
  }
  params.set("page", String(page));
  params.set("size", String(PAGE_SIZE));
  return params;
}

/** Genre and language choices: what the results hold, plus the one already chosen so it can be undone. */
export function facetsOf(movies: readonly Movie[], genre: string | null, language: string | null) {
  const unique = (values: (string | null)[]) => [...new Set(values.filter((v): v is string => !!v))].sort();
  return {
    genres: unique([...movies.flatMap((m) => m.genres), genre]),
    languages: unique([...movies.map((m) => m.language), language]),
  };
}
