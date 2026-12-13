import { afterEach, expect, test, vi } from "vitest";
import { cities, movie, movies, showDetail, shows } from "./catalog";

afterEach(() => vi.unstubAllGlobals());

test.each([
  [() => movies(new URLSearchParams({ q: "salt & orbit", size: "20" })), "/v1/movies?q=salt+%26+orbit&size=20"],
  [() => movies(), "/v1/movies"],
  [() => movie("a/b"), "/v1/movies/a%2Fb"],
  [() => shows(new URLSearchParams({ movieId: "m", city: "Delhi" })), "/v1/shows?movieId=m&city=Delhi"],
  [() => showDetail("s1"), "/v1/shows/s1"],
  [() => cities(), "/v1/cities"],
])("a public read carries no token (%#)", async (call, path) => {
  const fetch = vi.fn(async () => new Response("{}", { status: 200 }));
  vi.stubGlobal("fetch", fetch);
  await call();
  const [url, init] = fetch.mock.calls[0] as unknown as [string, RequestInit];
  expect(url).toBe(`http://localhost:8088${path}`);
  expect(init.method).toBe("GET");
  expect(init.headers).toEqual({});
});
