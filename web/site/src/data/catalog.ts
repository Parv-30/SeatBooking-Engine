/* What pages read: Catalog through the gateway, or the samples when nothing answers. */
import * as api from "../api/catalog";
import { sampleCities, sampleMovie, sampleMovies, sampleShowDetail, sampleShows } from "./fixtures";
import { orSample } from "./listing";

/* Drawn posters are painted on a canvas, so the display face has to be there first. */
const face = document.fonts.load("800 80px 'Bricolage Grotesque Variable'").catch(() => []);

async function read<T>(live: () => Promise<T>, sample: () => T) {
  const [result] = await Promise.all([orSample(live, sample), face]);
  return result;
}

export const movieList = (params: URLSearchParams) => read(() => api.movies(params), () => sampleMovies(params));
export const movieById = (movieId: string) => read(() => api.movie(movieId), () => sampleMovie(movieId));
export const showList = (params: URLSearchParams) => read(() => api.shows(params), () => sampleShows(params));
export const showById = (showId: string) => read(() => api.showDetail(showId), () => sampleShowDetail(showId));
export const cityList = () => read(api.cities, sampleCities);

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
