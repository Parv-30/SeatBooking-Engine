/* Prototype data only, mirroring Catalog's sample movies and seed plan. Deleted in Task 4. */
import type { Movie, Page, Show, ShowDetail, Tier } from "../api/types";
import { layout } from "../lib/seats";

const SAMPLES: [title: string, language: string, genres: string[], minutes: number, overview: string][] = [
  ["The Last Signal", "en", ["Thriller", "Mystery"], 118, "A night-shift operator hears a call from a station that closed years ago."],
  ["Monsoon Tickets", "hi", ["Comedy", "Romance"], 132, "Two rival booking clerks share one umbrella and one deadline."],
  ["Salt and Orbit", "en", ["Science Fiction", "Drama"], 141, "A salt farmer's daughter talks her way onto the crew of a failing space station."],
  ["Harbour Lights", "en", ["Drama"], 104, "A retiring lighthouse keeper spends his last week teaching the man sent to replace him with a timer."],
  ["Paper Tigers of Pune", "hi", ["Action", "Comedy"], 149, "A print-shop crew takes on the landlord who wants their lane flattened by Friday."],
  ["The Ninth Row", "en", ["Horror", "Mystery"], 97, "An usher notices that the same empty seat is sold to someone new every night."],
  ["Kaveri Run", "ta", ["Adventure", "Family"], 126, "Three cousins follow their grandfather's hand-drawn map down the river before the floods arrive."],
  ["Grandmother's Algorithm", "ta", ["Family", "Comedy"], 111, "A village cook's recipe notebook turns out to predict the weather better than the forecast."],
];

const SAMPLE_MOVIES: Movie[] = SAMPLES.map(([title, language, genres, runtimeMinutes, overview], i) => ({
  movieId: `sample-${i + 1}`, title, overview, language, genres, runtimeMinutes, releaseDate: null, posterUrl: null,
}));

interface Screen { venueId: string; venueName: string; city: string; id: string; name: string; layout: "standard" | "large"; hotSlot?: string }

const venue = (venueId: string, venueName: string, city: string, screens: [string, "standard" | "large", string?][]) =>
  screens.map(([name, kind, hotSlot], i): Screen =>
    ({ venueId, venueName, city, id: `${venueId}-${i + 1}`, name, layout: kind, hotSlot }));

const SCREENS: Screen[] = [
  ...venue("mum-lumen", "Lumen Cineplex", "Mumbai", [["Screen 1", "standard"], ["Grand Screen", "large", "18:00"]]),
  ...venue("blr-orbit", "Orbit Pictures", "Bengaluru", [["Screen 1", "standard"], ["Screen 2", "standard"]]),
  ...venue("del-marigold", "Marigold Talkies", "Delhi", [["Screen 1", "standard"], ["Screen 2", "standard"]]),
];

const SLOTS = ["10:00", "14:00", "18:00", "21:00"];
const PRICES: Record<Tier, number> = { PREMIUM: 35000, GOLD: 25000, SILVER: 15000 };
const ZONE = "Asia/Kolkata";

export const CITIES = [...new Set(SCREENS.map((s) => s.city))];

let movies: Movie[] = SAMPLE_MOVIES;
let shows: Show[] | null = null;

function allShows(): Show[] {
  if (shows) return shows;
  const today = new Intl.DateTimeFormat("en-CA", { timeZone: ZONE }).format(new Date());
  shows = Array.from({ length: 7 }, (_, day) => {
    const date = new Date(`${today}T12:00:00Z`);
    date.setUTCDate(date.getUTCDate() + day);
    const iso = date.toISOString().slice(0, 10);
    return SCREENS.flatMap((screen, s) => SLOTS.map((slot, t): Show => {
      const movie = movies[(s + t * 3 + day) % movies.length];
      return {
        showId: `${screen.id}.${iso}.${slot.replace(":", "")}`, showVersion: 1,
        movieId: movie.movieId, movieTitle: movie.title, venueId: screen.venueId, venueName: screen.venueName,
        city: screen.city, venueTz: ZONE, screenName: screen.name, startsAt: `${iso}T${slot}:00+05:30`,
        hot: screen.hotSlot === slot, currency: "INR", minPricePaise: PRICES.SILVER, maxPricePaise: PRICES.PREMIUM,
        posterUrl: movie.posterUrl,
      };
    }));
  }).flat().sort((a, b) => Date.parse(a.startsAt) - Date.parse(b.startsAt));
  return shows;
}

const samplePage = (): Page<Movie> =>
  ({ items: SAMPLE_MOVIES, page: 0, size: 20, hasMore: false, attribution: null });

/** With `live`, asks a running Catalog first; anything but a non-empty page falls back to the samples. */
export async function loadMovies(live: boolean): Promise<Page<Movie>> {
  let result = samplePage();
  if (live) {
    try {
      const response = await fetch("/live-catalog/v1/movies?size=20", { signal: AbortSignal.timeout(2500) });
      if (response.status === 200) {
        const page = (await response.json()) as Page<Movie>;
        if (page.items.length > 0) result = page;
      }
    } catch {
      // Catalog is not running: the samples are the prototype's normal state.
    }
  }
  movies = result.items;
  shows = null;
  return result;
}

/** Upcoming shows of one film, earliest first. */
export function showsFor(movieId: string): Show[] {
  return allShows().filter((s) => s.movieId === movieId && Date.parse(s.startsAt) > Date.now());
}

export function upcomingShows(): Show[] {
  return allShows().filter((s) => Date.parse(s.startsAt) > Date.now());
}

export function showDetail(showId: string): ShowDetail {
  const show = allShows().find((s) => s.showId === showId);
  if (!show) throw new Error(`unknown show ${showId}`);
  const screen = SCREENS.find((s) => showId.startsWith(`${s.id}.`))!;
  return { show, prices: PRICES, seats: layout(screen.layout), attribution: null };
}

export const hasShow = (showId: string) => allShows().some((s) => s.showId === showId);
