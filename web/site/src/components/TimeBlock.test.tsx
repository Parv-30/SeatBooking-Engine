import { renderToStaticMarkup } from "react-dom/server";
import { MemoryRouter } from "react-router";
import { expect, test } from "vitest";
import type { Show } from "../api/types";
import { TimeBlock } from "./TimeBlock";

const POSTER = "https://image.tmdb.org/t/p/w500/p.jpg";
const show = {
  showId: "s1", movieTitle: "Monsoon", posterUrl: POSTER, startsAt: "2026-12-17T12:30:00Z", venueTz: "Asia/Kolkata",
  hot: false,
} as Show;

/*
 * TMDB's CDN sends Access-Control-Allow-Origin only to requests with an Origin, without Vary, cacheable for a year. One
 * load without CORS (a CSS background) leaves a cached copy that every later <img crossorigin> of the film is refused.
 */
test("a showtime block asks for its poster the same way every other image does", () => {
  const html = renderToStaticMarkup(
    <MemoryRouter><TimeBlock show={show} label="Screen 1" note="From ₹150" order={0} intro={false} /></MemoryRouter>,
  );
  expect(html).not.toContain("background-image");
  expect(html).toMatch(new RegExp(`<img[^>]*src="${POSTER}"`));
  expect(html).toMatch(/<img[^>]*crossorigin="anonymous"/i);
});
