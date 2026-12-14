/* What pages read: Catalog through the gateway or, under the dev server when nothing answers, the samples. */
import * as api from "../api/catalog";
import { orSample, type Sourced } from "./listing";

/* Drawn posters are painted on a canvas, so the display face has to be there first. */
const face = document.fonts.load("800 80px 'Bricolage Grotesque Variable'").catch(() => []);

type Samples = typeof import("./fixtures");

async function read<T>(live: () => Promise<T>, sample: (samples: Samples) => T) {
  // written out so that a production build drops the sample films altogether
  const answer: Promise<Sourced<T>> = import.meta.env.DEV
    ? orSample(live, async () => sample(await import("./fixtures")))
    : live().then((value) => ({ value, sample: false }));
  const [result] = await Promise.all([answer, face]);
  return result;
}

export const movieList = (params: URLSearchParams) => read(() => api.movies(params), (s) => s.sampleMovies(params));
export const movieById = (movieId: string) => read(() => api.movie(movieId), (s) => s.sampleMovie(movieId));
export const showList = (params: URLSearchParams) => read(() => api.shows(params), (s) => s.sampleShows(params));
export const showById = (showId: string) => read(() => api.showDetail(showId), (s) => s.sampleShowDetail(showId));
export const cityList = () => read(api.cities, (s) => s.sampleCities());

/** Several pages of films as one: the wall grows with "Show more". */
export async function movieWall(paramsFor: (page: number) => URLSearchParams, pages: number) {
  const results = await Promise.all(Array.from({ length: pages }, (_, page) => movieList(paramsFor(page))));
  const last = results[results.length - 1].value;
  return {
    value: {
      items: results.flatMap((r) => r.value.items), hasMore: last.hasMore,
      attribution: results.map((r) => r.value.attribution).find(Boolean) ?? null,
    },
    sample: results.some((r) => r.sample),
  };
}
