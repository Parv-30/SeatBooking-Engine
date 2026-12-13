import type { Movie, Page } from "../api/types";
import { loadMovies } from "./fixtures";

let pending: Promise<Page<Movie>> | null = null;

/** Loaded once per visit. The display face is awaited so drawn posters are set in it. */
export function catalog(): Promise<Page<Movie>> {
  pending ??= Promise.all([
    loadMovies(true),
    document.fonts.load("800 80px 'Bricolage Grotesque Variable'").catch(() => []),
  ]).then(([page]) => page);
  return pending;
}
