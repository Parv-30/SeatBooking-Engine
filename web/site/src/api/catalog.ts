/* Catalog's public reads, through the gateway. No token: a stale one must not break browsing. */
import { request } from "./http";
import type { Movie, Page, Show, ShowDetail } from "./types";

const query = (params?: URLSearchParams) => {
  const text = params?.toString();
  return text ? `?${text}` : "";
};
const id = encodeURIComponent;

export const movies = (params?: URLSearchParams) => request<Page<Movie>>(`/v1/movies${query(params)}`);
export const movie = (movieId: string) =>
  request<{ movie: Movie; attribution: string | null }>(`/v1/movies/${id(movieId)}`);
export const shows = (params: URLSearchParams) => request<Page<Show>>(`/v1/shows${query(params)}`);
export const showDetail = (showId: string) => request<ShowDetail>(`/v1/shows/${id(showId)}`);
export const cities = () => request<string[]>("/v1/cities");
