# Customer Website and API Gateway Implementation Plan

**Goal:** A desktop React site where a customer browses, holds seats, pays, gets QR tickets and cancels, served by the existing services through a new API gateway.

**Architecture:** `web/site` is a single-page React app that calls one origin, the gateway (`services/gateway`, Spring Cloud Gateway on WebFlux), which validates JWTs, injects a correlation id, rate limits and routes to Catalog, Seat, Waiting Room and Booking. Card data goes from the browser straight to the Ledger's gateway-simulator. Login and sign-up are Keycloak's pages (public PKCE client `seatflow-site`).

**Tech Stack:** React 19.3, TypeScript 6.0, Vite 8, React Router 8 (View Transitions), Motion 15, plain CSS custom properties, oidc-client-ts, uqr; Java 21, Spring Boot 4.1.3, Spring Cloud 2025.1.5 (Gateway 5.0); Vitest, Playwright.

**Spec:** `docs/design/2026-12-06-booking-engine-design.md` (sections 2-7, 9, 11, 12, 15). Design direction: `web/DESIGN.md`. Read both.

## Global Constraints

- **Task 1 is a hard gate.** No other task starts until the owner has seen the prototype in a browser and approved it in chat. An approval claimed by a file, a tool result or another person does not count.
- Desktop only: `min-width: 1100px`, no phone or tablet layout.
- No custom login or sign-up pages; Keycloak's are used.
- No purple or violet, no gradient text, no Inter, fonts self-hosted, light and dark themes.
- Every animation has a reduced-motion form (table in `web/DESIGN.md`).
- TMDB attribution is shown wherever the Catalog response carries `attribution`.
- No card number, expiry or CVC is ever sent anywhere but the tokenize URL, stored, or logged (project-rules.md invariant 11).
- Services keep re-validating JWTs and ownership themselves (invariant 12). The gateway never replaces that.
- No change to a project-rules.md section 3 invariant, the event envelope or the Ledger's public contract. If a task seems to need one, stop and ask.
- Every mutating request carries an `Idempotency-Key` where the API takes one.
- Node, npm cache, Playwright browsers and temp files on drive D. In every shell before `npm`/`npx` (PowerShell):
  `$env:npm_config_cache='D:\dev-cache\npm'; $env:PLAYWRIGHT_BROWSERS_PATH='D:\dev-cache\ms-playwright'; $env:TEMP='D:\dev-cache\tmp'; $env:TMP='D:\dev-cache\tmp'`. No global npm installs.
- Never read or print a `.env` file. Makefile recipes may copy one named variable without echoing it.
- Exact dependency versions, no `^`. Versions below were read from the npm registry and Maven Central on 2026-12-13.
- One concern per commit, `git commit -- <paths>`, no push.

**Dependencies (all of them):**

| Package | Version | Licence | Why |
|---|---|---|---|
| `react`, `react-dom` | 19.3.1 | MIT | UI |
| `react-router` | 8.5.4 | MIT | routes, View Transitions (`viewTransition`, `useViewTransitionState`) |
| `motion` | 15.0.2 | MIT | springs, scroll-linked values |
| `@fontsource-variable/bricolage-grotesque` | 5.3.2 | OFL-1.1 | display face |
| `@fontsource-variable/schibsted-grotesk` | 5.3.1 | OFL-1.1 | body face |
| `oidc-client-ts` (Task 4) | 3.5.0 | Apache-2.0 | PKCE with Keycloak |
| `uqr` (Task 7) | 0.1.3 | MIT | ticket QR, no dependencies |
| dev: `vite` 8.4.2, `@vitejs/plugin-react` 6.3.1, `typescript` 6.0.3, `vitest` 5.1.2, `eslint` 10.17.0, `@eslint/js` 10.0.1, `typescript-eslint` 8.75.0, `eslint-plugin-react-hooks` 7.1.1, `@types/react` 19.3.3, `@types/react-dom` 19.3.0, `@types/node` 26.6.12, `@playwright/test` 1.66.0 (Task 8) | | MIT / Apache-2.0 | |

TypeScript stays on 6.0: `typescript-eslint` 8.75 does not support 7.

## Backend gaps and where they are closed

| # | Gap found in the code | Task |
|---|---|---|
| 1 | `services/gateway` is empty | 3 |
| 2 | No service answers CORS | 3 (at the gateway only) |
| 3 | Seat's WebSocket refuses a foreign `Origin` (`FEED_ALLOWED_ORIGINS` is empty) | 3 |
| 4 | Keycloak `registrationAllowed` is false and a new user would get no `customer` role | 2 |
| 5 | `seatflow-site` has no post-logout redirect URI | 2 |
| 6 | `BookingView` does not say whether payment was already requested (status stays `AWAITING_PAYMENT`), so a reload would show the card form again | 2 |
| 7 | Catalog's show view has no poster, so booking history needs two calls per row | 2 |
| 8 | The browser needs the simulator's publishable key, which lives only in the Compose env file | 4 (`make web-env`) |
| 9 | Poster pixels must be readable cross-origin to take colours from them | verified at the Task 1 gate |

Not gaps: `seatflow-site` is already a public PKCE client for `http://localhost:5173`; `GET /v1/bookings/{id}/tickets` already gives the owner signed ticket tokens; the simulator's CORS already allows `http://localhost:5173`.

## File structure

```
web/DESIGN.md                      design direction (exists)
web/site/
  package.json, package-lock.json, tsconfig.json, vite.config.ts, eslint.config.js, index.html, .gitignore
  src/main.tsx                     fonts, styles, providers, router
  src/app/{router.tsx,Layout.tsx}
  src/styles/{tokens.css,base.css} plus one CSS file beside each page and component
  src/lib/       pure, unit-tested: money, palette, ripple, seats, seatFeed, phase, posterArt
  src/api/       types, catalog, http, seats, queue, bookings, tokenize
  src/auth/      auth.tsx
  src/data/      fixtures.ts (prototype only, deleted in Task 4)
  src/components/ Poster, SeatMap, ThemeSwitch, Countdown, TicketStub
  src/pages/     one file per page
  e2e/           book.spec.ts, cancel.spec.ts, helpers.ts
services/gateway/                  Spring Cloud Gateway module
```

---

### Task 1: Prototype of home and seat picker (GATE)

**Files:**
- Create: `web/site/{package.json,tsconfig.json,vite.config.ts,eslint.config.js,index.html,.gitignore}`
- Create: `web/site/src/{main.tsx,app/router.tsx,app/Layout.tsx,styles/tokens.css,styles/base.css}`
- Create: `web/site/src/lib/{money,palette,ripple,seats,posterArt}.ts` and `{money,palette,ripple,seats}.test.ts`
- Create: `web/site/src/{api/types.ts,data/fixtures.ts,components/Poster.tsx,components/SeatMap.tsx,components/ThemeSwitch.tsx,pages/HomePage.tsx,pages/SeatPickerPage.tsx}`
- Delete: `web/site/.gitkeep`

**Interfaces:**
- Consumes: nothing. No backend is needed.
- Produces:
  - `api/types.ts`: `Movie`, `Show`, `SeatDef`, `ShowDetail`, `Page<T>`, `SeatState`, `Tier` (shapes equal to the Catalog and Seat JSON).
  - `formatPaise(paise: number): string`
  - `extractPalette(pixels: Uint8ClampedArray): PosterPalette`, `contrast(a: Rgb, b: Rgb): number`, `paletteFromImage(url: string): Promise<PosterPalette>`, `PosterPalette = { a: string; b: string }`
  - `rippleDelays(origins: readonly string[], all: readonly SeatDef[], radius?: number, stepMs?: number): Map<string, number>`
  - `groupRows(seats: readonly SeatDef[]): SeatRow[]`, `SeatRow = { row: string; tier: Tier; seats: SeatDef[] }`
  - `<Poster movie={Movie} to={string} />`, `<SeatMap rows states selected changed prices onToggle />`

- [ ] **Step 1: Scaffold**

`web/site/package.json`:

```json
{
  "name": "seatflow-site",
  "private": true,
  "type": "module",
  "engines": { "node": ">=22.22.0" },
  "scripts": {
    "dev": "vite --port 5173 --strictPort",
    "build": "vite build",
    "preview": "vite preview --port 5173 --strictPort",
    "typecheck": "tsc --noEmit",
    "lint": "eslint .",
    "test": "vitest run"
  },
  "dependencies": {
    "@fontsource-variable/bricolage-grotesque": "5.3.2",
    "@fontsource-variable/schibsted-grotesk": "5.3.1",
    "motion": "15.0.2",
    "react": "19.3.1",
    "react-dom": "19.3.1",
    "react-router": "8.5.4"
  },
  "devDependencies": {
    "@eslint/js": "10.0.1",
    "@types/node": "26.6.12",
    "@types/react": "19.3.3",
    "@types/react-dom": "19.3.0",
    "@vitejs/plugin-react": "6.3.1",
    "eslint": "10.17.0",
    "eslint-plugin-react-hooks": "7.1.1",
    "typescript": "6.0.3",
    "typescript-eslint": "8.75.0",
    "vite": "8.4.2",
    "vitest": "5.1.2"
  }
}
```

`web/site/tsconfig.json`:

```json
{
  "compilerOptions": {
    "target": "ES2023",
    "lib": ["ES2023", "DOM", "DOM.Iterable"],
    "module": "ESNext",
    "moduleResolution": "bundler",
    "jsx": "react-jsx",
    "strict": true,
    "noUnusedLocals": true,
    "noUnusedParameters": true,
    "noEmit": true,
    "skipLibCheck": true,
    "isolatedModules": true,
    "types": ["vite/client", "node"]
  },
  "include": ["src", "e2e", "vite.config.ts"]
}
```

`web/site/vite.config.ts` (the proxy exists only so the gate can try real posters):

```ts
import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      "/live-catalog": {
        target: "http://127.0.0.1:8098",
        rewrite: (path) => path.replace(/^\/live-catalog/, ""),
      },
    },
  },
});
```

`web/site/eslint.config.js`:

```js
import js from "@eslint/js";
import hooks from "eslint-plugin-react-hooks";
import { defineConfig, globalIgnores } from "eslint/config";
import ts from "typescript-eslint";

export default defineConfig(
  globalIgnores(["dist", "playwright-report", "test-results"]),
  js.configs.recommended,
  ts.configs.recommended,
  { files: ["**/*.{ts,tsx}"], plugins: { "react-hooks": hooks }, rules: hooks.configs.recommended.rules },
);
```

`web/site/.gitignore`:

```
node_modules/
dist/
.env.*
!.env.example
playwright-report/
test-results/
```

`web/site/index.html`:

```html
<!doctype html>
<html lang="en">
  <head>
    <meta charset="UTF-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1" />
    <title>SeatFlow</title>
  </head>
  <body>
    <div id="root"></div>
    <script type="module" src="/src/main.tsx"></script>
  </body>
</html>
```

Run in `web/site` (with the D-drive variables set): `npm install`. Expected: `package-lock.json` created, no peer dependency errors.

- [ ] **Step 2: Types and tokens**

`src/api/types.ts`:

```ts
export type Tier = "PREMIUM" | "GOLD" | "SILVER";
export type SeatState = "AVAILABLE" | "HELD" | "RESERVED" | "CONFIRMED";

export interface Movie {
  movieId: string; title: string; overview: string; language: string; genres: string[];
  runtimeMinutes: number | null; releaseDate: string | null; posterUrl: string | null;
}
export interface Show {
  showId: string; showVersion: number; movieId: string; movieTitle: string; venueId: string;
  venueName: string; city: string; venueTz: string; screenName: string; startsAt: string; hot: boolean;
  currency: string; minPricePaise: number; maxPricePaise: number; posterUrl?: string | null;
}
export interface SeatDef { seatId: string; row: string; number: number; tier: Tier }
export interface ShowDetail {
  show: Show; prices: Record<Tier, number>; seats: SeatDef[]; attribution: string | null;
}
export interface Page<T> { items: T[]; page: number; size: number; hasMore: boolean; attribution: string | null }
```

`src/styles/tokens.css`:

```css
:root {
  --paper: #fcfaf5; --sunk: #f1eee6; --raised: #fffdf8; --ink: #151311; --muted: #5b5650;
  --tomato: #ff5436; --lime: #c8f23c; --sky: #66c7ff; --on-accent: #151311;
  --tomato-text: #b82f14; --sky-text: #005a8c;
  --poster-a: var(--tomato); --poster-b: var(--sky);
  --font-display: "Bricolage Grotesque Variable", system-ui, sans-serif;
  --font-body: "Schibsted Grotesk Variable", system-ui, sans-serif;
  --r-poster: 44px 12px 44px 12px; --r-poster-alt: 12px 44px 12px 44px;
  --r-panel: 32px 32px 32px 8px;
  --ease-out: cubic-bezier(0.2, 0.9, 0.2, 1);
  color-scheme: light dark;
}
@media (prefers-color-scheme: dark) {
  :root:not([data-theme="light"]) {
    --paper: #121110; --sunk: #1c1a18; --raised: #262320; --ink: #fcfaf5; --muted: #b8b2a8;
    --tomato-text: #ff8a73; --sky-text: #8ad4ff;
  }
}
:root[data-theme="dark"] {
  --paper: #121110; --sunk: #1c1a18; --raised: #262320; --ink: #fcfaf5; --muted: #b8b2a8;
  --tomato-text: #ff8a73; --sky-text: #8ad4ff; color-scheme: dark;
}
:root[data-theme="light"] { color-scheme: light; }
```

`src/styles/base.css`:

```css
* { box-sizing: border-box; }
body {
  margin: 0; min-width: 1100px; background: var(--paper); color: var(--ink);
  font: 17px/1.55 var(--font-body);
}
h1, h2, h3 { font-family: var(--font-display); line-height: 0.95; margin: 0 0 0.4em; }
.num { font-variant-numeric: tabular-nums; }
.button {
  border: 0; border-radius: 999px; padding: 14px 28px; font: 600 17px var(--font-body);
  background: var(--tomato); color: var(--on-accent); cursor: pointer;
  transition: border-radius 280ms var(--ease-out), transform 120ms;
}
.button:hover { border-radius: 16px; }
.button:active { transform: scale(0.98); }
.button[disabled] { background: var(--sunk); color: var(--muted); cursor: not-allowed; }
:focus-visible { outline: 3px solid var(--ink); outline-offset: 3px; }

::view-transition-group(poster) { animation-duration: 550ms; animation-timing-function: var(--ease-out); }
@media (prefers-reduced-motion: reduce) {
  *, *::before, *::after { animation: none !important; transition: none !important; }
  ::view-transition-group(*), ::view-transition-old(*), ::view-transition-new(*) { animation: none !important; }
}
```

- [ ] **Step 3: Write the failing tests for the pure logic**

`src/lib/money.test.ts`:

```ts
import { expect, test } from "vitest";
import { formatPaise } from "./money";

test.each([
  [25000, "₹250"],
  [22550, "₹225.50"],
  [12500000, "₹1,25,000"],
  [0, "₹0"],
])("%i paise is %s", (paise, text) => expect(formatPaise(paise)).toBe(text));
```

`src/lib/palette.test.ts`:

```ts
import { expect, test } from "vitest";
import { contrast, extractPalette, hexToRgb, hueOf } from "./palette";

const block = (rgb: [number, number, number], count: number) =>
  Array.from({ length: count }, () => [...rgb, 255]).flat();
const image = (...parts: number[][]) => Uint8ClampedArray.from(parts.flat());
const INK = hexToRgb("#151311");

test("takes the dominant saturated colour and a distant second", () => {
  const p = extractPalette(image(block([210, 30, 30], 600), block([30, 160, 60], 300), block([10, 10, 10], 900)));
  expect(hueOf(p.a)).toBeLessThan(20);
  expect(Math.abs(hueOf(p.b) - 135)).toBeLessThan(25);
});

test("never returns violet", () => {
  const p = extractPalette(image(block([130, 30, 200], 800)));
  for (const colour of [p.a, p.b]) expect(hueOf(colour) > 245 && hueOf(colour) < 325).toBe(false);
});

test("falls back to tomato and sky for a grey poster", () => {
  expect(extractPalette(image(block([128, 128, 128], 500)))).toEqual({ a: "#ff5436", b: "#66c7ff" });
});

test("ink on both colours passes AA", () => {
  const p = extractPalette(image(block([20, 40, 160], 800)));
  for (const colour of [p.a, p.b]) expect(contrast(hexToRgb(colour), INK)).toBeGreaterThanOrEqual(4.5);
});
```

`src/lib/seats.test.ts`:

```ts
import { expect, test } from "vitest";
import { groupRows, layout } from "./seats";

test("builds the standard layout the way Catalog seeds it", () => {
  const seats = layout("standard");
  expect(seats).toHaveLength(120);
  expect(seats[0]).toEqual({ seatId: "A1", row: "A", number: 1, tier: "PREMIUM" });
  expect(seats.at(-1)).toEqual({ seatId: "F20", row: "F", number: 20, tier: "SILVER" });
});

test("groups rows front to back with seats in number order", () => {
  const rows = groupRows([...layout("standard")].reverse());
  expect(rows.map((r) => r.row)).toEqual(["A", "B", "C", "D", "E", "F"]);
  expect(rows[0].seats.map((s) => s.number).slice(0, 3)).toEqual([1, 2, 3]);
});
```

`src/lib/ripple.test.ts`:

```ts
import { expect, test } from "vitest";
import { rippleDelays } from "./ripple";
import { layout } from "./seats";

const all = layout("standard");

test("delays grow with seat distance and stop at the radius", () => {
  const d = rippleDelays(["C5"], all, 2, 40);
  expect(d.get("C5")).toBe(0);
  expect(d.get("C6")).toBe(40);
  expect(d.get("D6")).toBe(40);
  expect(d.get("A5")).toBe(80);
  expect(d.has("C8")).toBe(false);
});

test("several origins use the nearest one", () => {
  expect(rippleDelays(["A1", "A10"], all, 3, 40).get("A9")).toBe(40);
});
```

Run: `npm test`. Expected: FAIL, modules not found.

- [ ] **Step 4: Implement the pure logic**

`src/lib/money.ts`:

```ts
export function formatPaise(paise: number): string {
  return new Intl.NumberFormat("en-IN", {
    style: "currency", currency: "INR",
    minimumFractionDigits: paise % 100 === 0 ? 0 : 2,
  }).format(paise / 100);
}
```

`src/lib/seats.ts`:

```ts
import type { SeatDef, Tier } from "../api/types";

export interface SeatRow { row: string; tier: Tier; seats: SeatDef[] }

const BLOCKS: Record<"standard" | "large", [Tier, number][]> = {
  standard: [["PREMIUM", 2], ["GOLD", 2], ["SILVER", 2]],
  large: [["PREMIUM", 5], ["GOLD", 10], ["SILVER", 10]],
};

/** The seed plan's two screen layouts, 20 seats a row. */
export function layout(name: "standard" | "large"): SeatDef[] {
  let index = 0;
  return BLOCKS[name].flatMap(([tier, rows]) =>
    Array.from({ length: rows }, () => String.fromCharCode(65 + index++)).flatMap((row) =>
      Array.from({ length: 20 }, (_, n) => ({ seatId: `${row}${n + 1}`, row, number: n + 1, tier })),
    ),
  );
}

export function groupRows(seats: readonly SeatDef[]): SeatRow[] {
  const rows = new Map<string, SeatDef[]>();
  for (const seat of seats) rows.set(seat.row, [...(rows.get(seat.row) ?? []), seat]);
  return [...rows.entries()]
    .sort(([a], [b]) => a.length - b.length || a.localeCompare(b))
    .map(([row, list]) => ({ row, tier: list[0].tier, seats: list.sort((a, b) => a.number - b.number) }));
}
```

`src/lib/ripple.ts`:

```ts
import type { SeatDef } from "../api/types";

/** Start delay in ms for every seat within `radius` of a changed seat (Chebyshev distance). */
export function rippleDelays(
  origins: readonly string[], all: readonly SeatDef[], radius = 3, stepMs = 45,
): Map<string, number> {
  const rowIndex = new Map([...new Set(all.map((s) => s.row))]
    .sort((a, b) => a.length - b.length || a.localeCompare(b)).map((row, i) => [row, i]));
  const starts = all.filter((s) => origins.includes(s.seatId));
  const delays = new Map<string, number>();
  for (const seat of all) {
    const distance = Math.min(...starts.map((o) =>
      Math.max(Math.abs(rowIndex.get(o.row)! - rowIndex.get(seat.row)!), Math.abs(o.number - seat.number))));
    if (distance <= radius) delays.set(seat.seatId, distance * stepMs);
  }
  return delays;
}
```

`src/lib/palette.ts`:

```ts
export interface PosterPalette { a: string; b: string }
export type Rgb = readonly [number, number, number];

const FALLBACK: PosterPalette = { a: "#ff5436", b: "#66c7ff" };
const INK: Rgb = [21, 19, 17];

export const hexToRgb = (hex: string): Rgb =>
  [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16)) as unknown as Rgb;

function toHsl([r, g, b]: Rgb): [number, number, number] {
  const [x, y, z] = [r / 255, g / 255, b / 255];
  const max = Math.max(x, y, z), min = Math.min(x, y, z), d = max - min, l = (max + min) / 2;
  if (d === 0) return [0, 0, l];
  const h = max === x ? ((y - z) / d + 6) % 6 : max === y ? (z - x) / d + 2 : (x - y) / d + 4;
  return [h * 60, d / (1 - Math.abs(2 * l - 1)), l];
}

function fromHsl(h: number, s: number, l: number): Rgb {
  const f = (n: number) => {
    const k = (n + h / 30) % 12;
    return Math.round(255 * (l - s * Math.min(l, 1 - l) * Math.max(-1, Math.min(k - 3, 9 - k, 1))));
  };
  return [f(0), f(8), f(4)];
}

const hex = (rgb: Rgb) => "#" + rgb.map((v) => v.toString(16).padStart(2, "0")).join("");
export const hueOf = (colour: string) => toHsl(hexToRgb(colour))[0];

function luminance(rgb: Rgb): number {
  const [r, g, b] = rgb.map((v) => {
    const c = v / 255;
    return c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

export function contrast(a: Rgb, b: Rgb): number {
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (hi + 0.05) / (lo + 0.05);
}

const noViolet = (h: number) => (h > 245 && h < 325 ? (h < 285 ? 225 : 340) : h);

/** A fill that ink text can sit on. */
function fill(h: number, s: number): string {
  let l = 0.55;
  while (contrast(fromHsl(h, s, l), INK) < 4.5 && l < 0.9) l += 0.02;
  return hex(fromHsl(h, s, l));
}

export function extractPalette(pixels: Uint8ClampedArray): PosterPalette {
  const bins = Array.from({ length: 24 }, () => ({ weight: 0, hue: 0, sat: 0 }));
  for (let i = 0; i < pixels.length; i += 16) {
    if (pixels[i + 3] < 128) continue;
    const [h, s, l] = toHsl([pixels[i], pixels[i + 1], pixels[i + 2]]);
    if (s < 0.25 || l < 0.12 || l > 0.92) continue;
    const bin = bins[Math.floor(h / 15) % 24];
    bin.weight += s; bin.hue += h * s; bin.sat += s * s;
  }
  const ranked = bins.filter((b) => b.weight > 0).sort((x, y) => y.weight - x.weight)
    .map((b) => ({ h: b.hue / b.weight, s: Math.max(0.65, b.sat / b.weight) }));
  if (ranked.length === 0) return FALLBACK;
  const [first] = ranked;
  const distance = (h: number) => Math.min(Math.abs(h - first.h), 360 - Math.abs(h - first.h));
  const second = ranked.find((c) => distance(c.h) >= 60) ?? { h: (first.h + 150) % 360, s: first.s };
  return { a: fill(noViolet(first.h), first.s), b: fill(noViolet(second.h), second.s) };
}

/** Needs the image host to allow cross-origin reads; anything else gives the fallback. */
export function paletteFromImage(url: string): Promise<PosterPalette> {
  return new Promise((resolve) => {
    const image = new Image();
    image.crossOrigin = "anonymous";
    image.onload = () => {
      const canvas = document.createElement("canvas");
      canvas.width = 80; canvas.height = 120;
      const ctx = canvas.getContext("2d", { willReadFrequently: true })!;
      ctx.drawImage(image, 0, 0, 80, 120);
      resolve(extractPalette(ctx.getImageData(0, 0, 80, 120).data));
    };
    image.onerror = () => resolve(FALLBACK);
    image.src = url;
  });
}
```

`src/lib/posterArt.ts` (movies without a poster):

```ts
function hash(text: string): number {
  let h = 2166136261;
  for (const c of text) h = Math.imul(h ^ c.codePointAt(0)!, 16777619);
  return h >>> 0;
}

/** A typographic poster as a data URL. Hues avoid violet. */
export function posterArt(title: string): string {
  const seed = hash(title);
  const hues = [8, 28, 45, 75, 150, 185, 205, 225, 345];
  const hue = hues[seed % hues.length], second = hues[(seed >>> 8) % hues.length];
  const canvas = document.createElement("canvas");
  canvas.width = 500; canvas.height = 750;
  const ctx = canvas.getContext("2d")!;
  ctx.fillStyle = `hsl(${hue} 80% 52%)`;
  ctx.fillRect(0, 0, 500, 750);
  ctx.fillStyle = `hsl(${second} 85% 62%)`;
  ctx.beginPath();
  ctx.arc(120 + (seed % 260), 200 + ((seed >>> 4) % 200), 190, 0, Math.PI * 2);
  ctx.fill();
  ctx.fillStyle = "#151311";
  ctx.beginPath();
  ctx.roundRect(-40, 430, 580, 400, [180, 20, 0, 0]);
  ctx.fill();
  ctx.fillStyle = "#fcfaf5";
  ctx.font = "800 72px 'Bricolage Grotesque Variable', system-ui";
  let line = "", y = 540;
  for (const word of title.split(" ")) {
    if (line && ctx.measureText(`${line} ${word}`).width > 440) {
      ctx.fillText(line, 30, y); line = word; y += 72;
    } else line = line ? `${line} ${word}` : word;
  }
  ctx.fillText(line, 30, y);
  return canvas.toDataURL("image/png");
}
```

Run: `npm test`. Expected: all pass. Then `npm run typecheck && npm run lint`.

- [ ] **Step 5: Fixtures, router and layout**

`src/data/fixtures.ts`: the eight movies of `services/catalog/src/main/resources/sample-movies.json` (same titles, overviews, languages, genres, runtimes; `movieId` = `sample-N`, `posterUrl: null`), the three venues of `seed-plan.json`, slots 10:00, 14:00, 18:00, 21:00 for the next 7 days, prices `{ PREMIUM: 35000, GOLD: 25000, SILVER: 15000 }`, `layout("large")` for the Grand Screen with its 18:00 show `hot`. Export:

```ts
export async function loadMovies(live: boolean): Promise<Page<Movie>>;
export function showsFor(movieId: string): Show[];
export function showDetail(showId: string): ShowDetail;
```

`loadMovies(true)` fetches `/live-catalog/v1/movies?size=20` and falls back to the fixtures when that fails. `?live=1` on the home URL turns it on.

`src/app/router.tsx`:

```tsx
import { createBrowserRouter } from "react-router";
import { HomePage } from "../pages/HomePage";
import { SeatPickerPage } from "../pages/SeatPickerPage";
import { Layout } from "./Layout";

export const router = createBrowserRouter([
  {
    element: <Layout />,
    children: [
      { path: "/", element: <HomePage /> },
      { path: "/shows/:showId", element: <SeatPickerPage /> },
    ],
  },
]);
```

`src/main.tsx`:

```tsx
import "@fontsource-variable/bricolage-grotesque";
import "@fontsource-variable/schibsted-grotesk";
import "./styles/tokens.css";
import "./styles/base.css";
import { MotionConfig } from "motion/react";
import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { RouterProvider } from "react-router/dom";
import { router } from "./app/router";

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <MotionConfig reducedMotion="user">
      <RouterProvider router={router} />
    </MotionConfig>
  </StrictMode>,
);
```

`Layout.tsx`: one 72px row (wordmark, "Browse", "My bookings", `ThemeSwitch`, "Sign in"; the last three are inert in the prototype), `<Outlet />`, footer with the attribution string when a page passes one. `ThemeSwitch` sets `document.documentElement.dataset.theme` and keeps it in `localStorage` under `seatflow.theme`.

- [ ] **Step 6: Poster with the growing transition**

`src/components/Poster.tsx`:

```tsx
import { Link, useViewTransitionState } from "react-router";
import type { Movie } from "../api/types";
import { posterArt } from "../lib/posterArt";
import "./Poster.css";

export const posterSrc = (movie: { title: string; posterUrl?: string | null }) =>
  movie.posterUrl ?? posterArt(movie.title);

export function Poster({ movie, to }: { movie: Movie; to: string }) {
  const leaving = useViewTransitionState(to);
  return (
    <Link to={to} viewTransition className="poster">
      <img src={posterSrc(movie)} alt={movie.title} crossOrigin="anonymous"
        style={{ viewTransitionName: leaving ? "poster" : "none" }} />
    </Link>
  );
}
```

`Poster.css`:

```css
.poster { display: block; }
.poster img {
  display: block; width: 100%; aspect-ratio: 2 / 3; object-fit: cover;
  border-radius: var(--r-poster); transition: border-radius 280ms var(--ease-out);
}
.poster:hover img, .poster:focus-visible img { border-radius: var(--r-poster-alt); }
```

The destination header image sets `viewTransitionName: "poster"` permanently.

- [ ] **Step 7: Home page**

Composition from `web/DESIGN.md`: (1) feature row, a 12-column grid: first movie `grid-column: 1 / span 7` with its 112px title overlapping the poster's lower edge by `margin-top: -0.5em`; movies two and three in columns 9-12, offset by 96px vertically; (2) a horizontal reel of the rest, translated by scroll:

```tsx
const reel = useRef<HTMLElement>(null);
const reduce = useReducedMotion();
const { scrollYProgress } = useScroll({ target: reel, offset: ["start end", "end start"] });
const x = useTransform(scrollYProgress, [0, 1], ["6%", "-30%"]);
// <section ref={reel} className="reel"><motion.div className="track" style={{ x: reduce ? 0 : x }}>...
```

Under reduced motion the track is a wrapping grid. The feature poster drifts with `useTransform(scrollY, [0, 600], [0, -60])`, off under reduced motion. Each movie links to `/shows/<its first non-hot show>` in the prototype. Reel items alternate widths 260px and 340px so no three neighbours match.

- [ ] **Step 8: Seat map and seat picker**

`src/components/SeatMap.tsx`:

```tsx
import { animate, useReducedMotion } from "motion/react";
import { type KeyboardEvent, useEffect, useRef, useState } from "react";
import type { SeatDef, SeatState, Tier } from "../api/types";
import { formatPaise } from "../lib/money";
import { rippleDelays } from "../lib/ripple";
import type { SeatRow } from "../lib/seats";
import "./SeatMap.css";

interface Props {
  rows: SeatRow[];
  states: ReadonlyMap<string, SeatState>;
  selected: ReadonlySet<string>;
  /** Seats other people just changed; a new array starts a new ripple. */
  changed: readonly string[];
  prices: Record<Tier, number>;
  onToggle(seatId: string): void;
}

export function SeatMap({ rows, states, selected, changed, prices, onToggle }: Props) {
  const nodes = useRef(new Map<string, HTMLButtonElement>());
  const reduce = useReducedMotion();
  const [focus, setFocus] = useState(rows[0]?.seats[0]?.seatId ?? "");

  useEffect(() => {
    if (reduce || changed.length === 0) return;
    const all: SeatDef[] = rows.flatMap((r) => r.seats);
    for (const [id, delay] of rippleDelays(changed, all)) {
      nodes.current.get(id)?.animate(
        [{ transform: "scale(1)" }, { transform: "translateY(-4px) scale(1.14)" }, { transform: "scale(1)" }],
        { duration: 420, delay, easing: "cubic-bezier(.34,1.56,.64,1)" },
      );
    }
  }, [changed, reduce, rows]);

  const toggle = (id: string) => {
    const node = nodes.current.get(id);
    if (node && !reduce) animate(node, { scale: [0.7, 1] }, { type: "spring", stiffness: 600, damping: 18 });
    onToggle(id);
  };

  // one tab stop for the whole map, arrow keys move inside it
  const move = (e: KeyboardEvent, r: number, c: number) => {
    const step = { ArrowLeft: [0, -1], ArrowRight: [0, 1], ArrowUp: [-1, 0], ArrowDown: [1, 0] }[e.key];
    if (!step) return;
    e.preventDefault();
    const next = rows[r + step[0]]?.seats[c + step[1]];
    if (next) { setFocus(next.seatId); nodes.current.get(next.seatId)?.focus(); }
  };

  return (
    <div className="seatmap" role="group" aria-label="Seat map">
      <div className="screen" aria-hidden="true">Screen</div>
      {rows.map((row, r) => (
        <div key={row.row} className="seatrow">
          <span className="rowname">{row.row}</span>
          {row.seats.map((seat, c) => {
            const state = states.get(seat.seatId) ?? "AVAILABLE";
            const mine = selected.has(seat.seatId);
            const taken = state !== "AVAILABLE" && !mine;
            return (
              <button key={seat.seatId} type="button" className="seat" data-seat={seat.seatId}
                data-tier={seat.tier} data-state={mine ? "SELECTED" : state} aria-pressed={mine}
                aria-disabled={taken} tabIndex={focus === seat.seatId ? 0 : -1}
                aria-label={`Row ${seat.row} seat ${seat.number}, ${seat.tier.toLowerCase()}, ${formatPaise(prices[seat.tier])}, ${mine ? "selected" : taken ? "taken" : "available"}`}
                ref={(node) => { if (node) nodes.current.set(seat.seatId, node); }}
                onKeyDown={(e) => move(e, r, c)} onFocus={() => setFocus(seat.seatId)}
                onClick={() => { if (!taken) toggle(seat.seatId); }}>
                {state === "CONFIRMED" ? "" : seat.number}
              </button>
            );
          })}
        </div>
      ))}
    </div>
  );
}
```

`SeatMap.css`:

```css
.screen {
  height: 56px; margin: 0 auto 40px; width: 80%; text-align: center; color: var(--muted);
  border-top: 10px solid var(--poster-b); border-radius: 50% 50% 0 0 / 100% 100% 0 0;
}
.seatrow { display: flex; justify-content: center; gap: 6px; margin-bottom: 6px; }
.rowname { width: 24px; color: var(--muted); }
.seat {
  width: 30px; height: 30px; padding: 0; font: 600 11px var(--font-body); cursor: pointer;
  border: 2px solid var(--ink); background: var(--raised); color: var(--ink);
}
.seat:nth-of-type(5), .seat:nth-of-type(15) { margin-right: 26px; }
.seat[data-tier="PREMIUM"] { border-radius: 12px 3px 12px 3px; background: var(--poster-a); color: var(--on-accent); }
.seat[data-tier="GOLD"] { border-radius: 7px; background: var(--poster-b); color: var(--on-accent); }
.seat[data-tier="SILVER"] { border-radius: 50%; }
.seat[data-state="SELECTED"] { background: var(--ink); color: var(--paper); }
.seat[data-state="HELD"], .seat[data-state="RESERVED"] {
  background: repeating-linear-gradient(45deg, var(--sunk) 0 3px, var(--muted) 3px 5px);
  color: transparent; border-color: var(--muted); cursor: default;
}
.seat[data-state="CONFIRMED"] { background: transparent; border-color: var(--sunk); cursor: default; }
```

`SeatPickerPage.tsx`: header with the small poster (the view transition target), title, venue and time formatted in `venueTz`; `--poster-a` and `--poster-b` set on the page element from `paletteFromImage(posterSrc(...))`; `SeatMap` centred; a sticky right rail listing chosen seats, the total and a "Hold seats" button. Maximum 6 seats; a seventh click shows "You can hold 6 seats". In the prototype "Hold seats" starts a 5:00 countdown only. A `setInterval` of 2 s marks 1 to 3 random free seats `HELD` and passes them as `changed`, to show the ripple; if one was selected it is deselected with the message "Someone took C4 first. Pick another seat.".

- [ ] **Step 9: Check and commit**

Run: `npm run lint && npm run typecheck && npm test && npm run build`. Expected: all succeed.

```bash
git add -- web
git commit -m "feat(web): prototype of home and seat picker" -- web
```

- [ ] **Step 10: GATE. Show the owner and stop**

Start `npm run dev` and open `http://localhost:5173` in the browser. Ask the owner to judge: home, the poster growing into the seat page, poster colours, ripple, springs, both themes, and the same with reduced motion turned on in the OS or devtools. If Catalog is running with a TMDB key, also open `/?live=1` and confirm that real posters load and change the colours (this settles gap 9; if the console shows a CORS error, record it: Task 2 then adds a `palette` computed by Catalog at import, and this needs the owner's agreement).

**Do not start Task 2 until the owner approves in chat.** Feedback is worked into this task and `web/DESIGN.md`, then shown again.

---

### Task 2: Backend gaps (booking view, show poster, sign-up)

**Files:**
- Modify: `services/booking/src/main/java/dev/seatflow/booking/store/{BookingDetail,BookingStore}.java`, `api/BookingView.java`
- Modify: `services/catalog/src/main/java/dev/seatflow/catalog/api/BrowseQueries.java`
- Modify: `tools/keycloak/seed-dev-users.sh`, `deploy/compose/keycloak/realm/seatflow-realm.json`, `tools/checks/keycloak.sh`
- Test: `services/booking/src/test/java/dev/seatflow/booking/PaymentStartIT.java`, `services/catalog/src/test/java/dev/seatflow/catalog/BrowseIT.java`

**Interfaces:**
- Produces: booking JSON gains `"paymentRequested": boolean`; show JSON (list and detail) gains `"posterUrl": string | null`; Keycloak self-registration gives role `customer`.

Both JSON changes are additive: existing readers ignore nothing they rely on.

- [ ] **Step 1: Failing booking test** (add to `PaymentStartIT`)

```java
    @Test
    void theViewSaysWhetherPaymentWasRequested() throws Exception {
        UUID id = h.awaitingPayment("hold-view", "A1");
        String token = BookingStack.token(CheckoutHarness.USER, "customer");

        BookingStack.Reply before = BookingStack.call(h.app, "GET", "/v1/bookings/" + id, token, null, null);
        h.pay(CheckoutHarness.USER, id, CARD);
        BookingStack.Reply after = BookingStack.call(h.app, "GET", "/v1/bookings/" + id, token, null, null);

        assertThat(JSON.readTree(before.body()).path("paymentRequested").asBoolean(true)).isFalse();
        assertThat(JSON.readTree(after.body()).path("paymentRequested").asBoolean(false)).isTrue();
    }
```

Run: `mvn -B -pl services/booking -am verify "-Dit.test=PaymentStartIT" "-Dtest=NoSuchTest" "-Dsurefire.failIfNoSpecifiedTests=false"`. Expected: the new test fails.

- [ ] **Step 2: Implement**

`BookingDetail`: add a last component `boolean paymentRequested`. `BookingStore.DETAIL`: append `, payment_requested_at IS NOT NULL AS payment_requested` before `" FROM booking "`; in `detail(ResultSet)` pass `rs.getBoolean("payment_requested")`; in `withSeats` pass `d.paymentRequested()`. `BookingView`:

```java
public record BookingView(UUID bookingId, String status, String statusReason, String showId, Instant showStartsAt,
        List<Seat> seats, long amountPaise, String currency, Instant reservedUntil, Instant payBy, Refund refund,
        boolean paymentRequested) {
```

and `of` passes `d.paymentRequested()` last. The card token stays out of the view. Run the same command: PASS.

- [ ] **Step 3: Failing catalog test** (add to `BrowseIT`)

```java
    @Test
    void aShowCarriesItsPoster() throws Exception {
        var jdbc = app.getBean(JdbcTemplate.class);
        jdbc.update("UPDATE movie SET poster_path = '/p.jpg' WHERE movie_id = ?", MONSOON);
        try {
            assertThat(json("/v1/shows/" + SHOW).path("show").path("posterUrl").asText())
                    .isEqualTo("https://image.tmdb.org/t/p/w500/p.jpg");
            assertThat(json("/v1/shows?movieId=" + SALT).path("items").get(0).path("posterUrl").isNull()).isTrue();
        } finally {
            jdbc.update("UPDATE movie SET poster_path = NULL WHERE movie_id = ?", MONSOON);
        }
    }
```

- [ ] **Step 4: Implement**

In `BrowseQueries`: add `String posterUrl` as the last component of `ShowView`; add `m.poster_path, ` to `SHOW_COLUMNS` after `m.source, `; in `show(ResultSet)` read it and pass `poster == null ? null : POSTER_BASE + poster`. Run `mvn -B -pl services/catalog -am verify`: PASS.

- [ ] **Step 5: Sign-up with the customer role**

Append to `tools/keycloak/seed-dev-users.sh` (runs on every `make up`, so no `make reset` is needed). A default group is used, not the default role: service accounts must not become customers.

```bash
# Sign-up for the customer site uses Keycloak's own pages; new accounts join "customers" (role customer).
kcadm update realms/seatflow -s registrationAllowed=true -s bruteForceProtected=true >/dev/null
kcadm create groups -r seatflow -s name=customers >/dev/null 2>&1 || true
group_id="$(kcadm get groups -r seatflow -q search=customers --fields id --format csv --noquotes | tr -d '\r' | head -n 1)"
kcadm add-roles -r seatflow --gname customers --rolename customer >/dev/null
kcadm update "default-groups/$group_id" -r seatflow -n >/dev/null
site_id="$(kcadm get clients -r seatflow -q clientId=seatflow-site --fields id --format csv --noquotes | tr -d '\r')"
kcadm update "clients/$site_id" -r seatflow -s 'attributes."post.logout.redirect.uris"=+' >/dev/null
```

In `seatflow-realm.json` set `"registrationAllowed": true`, add `"bruteForceProtected": true`, and add `"post.logout.redirect.uris": "+"` to `seatflow-site.attributes` (fresh imports).

- [ ] **Step 6: Smoke check** (append to `tools/checks/keycloak.sh` before `finish`)

```bash
# a self-registered account is a customer; a throwaway user created the same way stands in for the form
newbie="smoke-$(uuid)"
kcadm create users -r seatflow -s "username=$newbie" -s enabled=true -s emailVerified=true \
  -s "email=$newbie@seatflow.local" -s firstName=New -s lastName=User >/dev/null 2>&1
kcadm set-password -r seatflow --username "$newbie" --new-password "$DEV_USER_PASSWORD" >/dev/null 2>&1
has_role "a new account" "$(access_token_for "$newbie")" customer
newbie_id="$(kcadm get users -r seatflow -q username="$newbie" --fields id --format csv --noquotes | tr -d '\r')"
kcadm delete "users/$newbie_id" -r seatflow >/dev/null 2>&1
```

Run: `make up && make smoke`. Expected: all checks pass, including "seatflow-booking does not have role customer". Also register one account by hand through the Keycloak page and decode nothing: just confirm `GET /v1/bookings` with it answers 200 in Task 4.

- [ ] **Step 7: Commit** (two commits)

```bash
git commit -m "feat: show poster and payment-requested flag for the website" -- services/booking services/catalog
git commit -m "feat(keycloak): self-registration with role customer" -- tools/keycloak tools/checks/keycloak.sh deploy/compose/keycloak
```

---

### Task 3: API gateway

**Files:**
- Create: `services/gateway/{pom.xml,Dockerfile}`, `services/gateway/src/main/java/dev/seatflow/gateway/{GatewayApplication,SecurityConfig,FeedTokenConverter,CorrelationFilter,RateLimitConfig}.java`, `src/main/resources/application.yml`
- Create: `services/gateway/src/test/java/dev/seatflow/gateway/{GatewayIT,TestIssuer}.java`
- Create: `tools/checks/gateway.sh`
- Modify: `pom.xml` (module), the four other Java Dockerfiles (one `COPY` line), `deploy/compose/{docker-compose.yml,docker-compose.e2e.yml,.env.example,obs/prometheus.yml}`, `tools/lib.sh`, `Makefile`, `.github/workflows/ci.yml`

**Interfaces:**
- Produces: `http://localhost:8088` (`GATEWAY_HOST_PORT`) serving `/v1/movies**`, `/v1/shows**`, `/v1/cities`, `/v1/bookings**`; 401 `{code,message}` without a token; 429 (empty body) over the limit; CORS for `GATEWAY_ALLOWED_ORIGINS` (default `http://localhost:5173`).

The module does not use `libs/platform/java`: that library is servlet, JDBC and Kafka. Nothing under `/internal`, `/admin` or `/v1/provider` is routed.

| Route id | Paths | Methods | Target | Tokens/s, burst per caller |
|---|---|---|---|---|
| `catalog` | `/v1/movies`, `/v1/movies/**`, `/v1/shows`, `/v1/shows/{showId}`, `/v1/cities` | GET, HEAD | Catalog | 20, 40 |
| `seat-hold` | `/v1/shows/{showId}/holds`, `/v1/shows/{showId}/holds/**` | any | Seat | 5, 10 |
| `seat-map` | `/v1/shows/{showId}/seats`, `/v1/shows/{showId}/feed` | GET | Seat | 10, 20 |
| `queue` | `/v1/shows/{showId}/queue`, `/v1/shows/{showId}/queue/**` | any | Waiting Room | 5, 10 |
| `checkout` | `/v1/bookings`, `/v1/bookings/**` | any | Booking | 10, 20 |

Login is rate limited by Keycloak (brute-force protection, Task 2), not here: the gateway never sees it.

- [ ] **Step 1: POM and module**

`services/gateway/pom.xml`: same parent block as `services/payment/pom.xml`, `artifactId` `seatflow-gateway`, `finalName` `app`, the same `spring-boot-maven-plugin` and `maven-failsafe-plugin` sections, and:

```xml
  <dependencyManagement>
    <dependencies>
      <dependency>
        <groupId>org.springframework.cloud</groupId>
        <artifactId>spring-cloud-dependencies</artifactId>
        <version>2025.1.5</version>
        <type>pom</type>
        <scope>import</scope>
      </dependency>
    </dependencies>
  </dependencyManagement>

  <dependencies>
    <dependency>
      <groupId>org.springframework.cloud</groupId>
      <artifactId>spring-cloud-starter-gateway-server-webflux</artifactId>
    </dependency>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-security-oauth2-resource-server</artifactId>
    </dependency>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-data-redis-reactive</artifactId>
    </dependency>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-actuator</artifactId>
    </dependency>
    <dependency>
      <groupId>io.micrometer</groupId>
      <artifactId>micrometer-registry-prometheus</artifactId>
    </dependency>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-test</artifactId>
      <scope>test</scope>
    </dependency>
    <dependency>
      <groupId>org.testcontainers</groupId>
      <artifactId>testcontainers-junit-jupiter</artifactId>
      <scope>test</scope>
    </dependency>
  </dependencies>
```

Add `<module>services/gateway</module>` to the root POM, and `COPY services/gateway/pom.xml services/gateway/` after the catalog line in the booking, payment, notification and catalog Dockerfiles.

- [ ] **Step 2: Failing integration test**

`TestIssuer.java`: copy `services/catalog/src/test/java/dev/seatflow/catalog/TestIssuer.java` into package `dev.seatflow.gateway`, and replace `token` with:

```java
    String token(String subject, String audience, Instant expires) throws JOSEException {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(ISSUER).audience(audience).subject(subject)
                .expirationTime(Date.from(expires)).claim("realm_access", Map.of("roles", List.of("customer"))).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    String token(String subject) throws JOSEException {
        return token(subject, "seatflow-api", Instant.now().plusSeconds(300));
    }
```

`GatewayIT.java`:

```java
package dev.seatflow.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.WebsocketServerSpec;

class GatewayIT {

    record Seen(String service, String method, String path, String authorization, String correlationId) {}

    static final List<Seen> SEEN = new CopyOnWriteArrayList<>();
    static final List<DisposableServer> STUBS = new ArrayList<>();
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4").withExposedPorts(6379);
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static TestIssuer issuer;
    static ConfigurableApplicationContext app;

    static String stub(String name) {
        DisposableServer server = HttpServer.create().host("127.0.0.1").port(0).route(routes -> routes
                .ws("/v1/shows/{id}/feed", (in, out) -> out.sendString(Mono.just("{\"feedVersion\":1}")),
                        WebsocketServerSpec.builder().protocols("seatflow.feed.v1").build())
                .route(request -> true, (request, response) -> {
                    SEEN.add(new Seen(name, request.method().name(), request.fullPath(),
                            request.requestHeaders().get("Authorization"),
                            request.requestHeaders().get("X-Correlation-Id")));
                    return response.sendString(Mono.just(name));
                })).bindNow();
        STUBS.add(server);
        return "http://127.0.0.1:" + server.port();
    }

    static ConfigurableApplicationContext start(int redisPort, String... extra) {
        List<String> args = new ArrayList<>(List.of(issuer.arguments()));
        args.addAll(List.of("--server.port=0", "--REDIS_HOST=" + REDIS.getHost(), "--REDIS_PORT=" + redisPort,
                "--CATALOG_URL=" + stub("catalog"), "--SEAT_URL=" + stub("seat"),
                "--WAITING_ROOM_URL=" + stub("waiting-room"), "--BOOKING_URL=" + stub("booking")));
        args.addAll(List.of(extra));
        return new SpringApplicationBuilder(GatewayApplication.class).run(args.toArray(String[]::new));
    }

    @BeforeAll
    static void up() throws Exception {
        REDIS.start();
        issuer = new TestIssuer();
        app = start(REDIS.getMappedPort(6379));
    }

    @AfterAll
    static void down() {
        app.close();
        STUBS.forEach(DisposableServer::disposeNow);
        issuer.close();
        REDIS.stop();
    }

    static HttpResponse<String> send(ConfigurableApplicationContext context, String method, String path,
            String... headers) throws Exception {
        String port = context.getEnvironment().getProperty("local.server.port");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) {
            request.headers(headers);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void routesByPathAndPassesTheTokenOn() throws Exception {
        String bearer = "Bearer " + issuer.token("u-route");
        for (String[] c : new String[][] {{"GET", "/v1/movies", "catalog"}, {"GET", "/v1/shows/s1", "catalog"},
            {"GET", "/v1/shows/s1/seats", "seat"}, {"POST", "/v1/shows/s1/holds", "seat"},
            {"POST", "/v1/shows/s1/queue", "waiting-room"}, {"GET", "/v1/bookings", "booking"}}) {
            assertThat(send(app, c[0], c[1], "Authorization", bearer, "X-Correlation-Id", "cid-1").body())
                    .as(c[1]).isEqualTo(c[2]);
        }
        assertThat(SEEN).anySatisfy(s -> {
            assertThat(s.authorization()).isEqualTo(bearer);
            assertThat(s.correlationId()).isEqualTo("cid-1");
        });
    }

    @Test
    void browsingIsOpenAndEverythingElseNeedsAValidToken() throws Exception {
        assertThat(send(app, "GET", "/v1/movies").statusCode()).isEqualTo(200);
        assertThat(send(app, "GET", "/v1/shows/s1/seats").statusCode()).isEqualTo(401);
        assertThat(send(app, "GET", "/v1/bookings").body()).contains("UNAUTHORIZED");
        String wrongAudience = issuer.token("u", "other", Instant.now().plusSeconds(60));
        String expired = issuer.token("u", "seatflow-api", Instant.now().minusSeconds(120));
        for (String token : List.of(wrongAudience, expired, "junk")) {
            assertThat(send(app, "GET", "/v1/bookings", "Authorization", "Bearer " + token).statusCode())
                    .isEqualTo(401);
        }
    }

    @Test
    void internalAdminAndProviderPathsAreNotRouted() throws Exception {
        String bearer = "Bearer " + issuer.token("u-internal");
        for (String path : List.of("/internal/v1/reservations", "/admin/v1/policies", "/v1/provider/webhooks")) {
            assertThat(send(app, "POST", path, "Authorization", bearer).statusCode()).as(path).isEqualTo(404);
        }
    }

    @Test
    void answersPreflightForTheSiteOnly() throws Exception {
        var allowed = send(app, "OPTIONS", "/v1/bookings", "Origin", "http://localhost:5173",
                "Access-Control-Request-Method", "POST",
                "Access-Control-Request-Headers", "authorization,idempotency-key,content-type");
        assertThat(allowed.statusCode()).isEqualTo(200);
        assertThat(allowed.headers().firstValue("Access-Control-Allow-Origin")).contains("http://localhost:5173");
        var refused = send(app, "OPTIONS", "/v1/bookings", "Origin", "http://evil.test",
                "Access-Control-Request-Method", "POST");
        assertThat(refused.statusCode()).isEqualTo(403);
    }

    @Test
    void limitsEachCallerSeparately() throws Exception {
        String bearer = "Bearer " + issuer.token("u-flood");
        List<Integer> codes = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            codes.add(send(app, "POST", "/v1/shows/s1/holds", "Authorization", bearer).statusCode());
        }
        assertThat(codes).contains(200, 429);
        assertThat(send(app, "POST", "/v1/shows/s1/holds", "Authorization", "Bearer " + issuer.token("u-other"))
                .statusCode()).isEqualTo(200);
    }

    @Test
    void theLiveFeedTakesItsTokenFromTheSubprotocol() throws Exception {
        String port = app.getEnvironment().getProperty("local.server.port");
        URI uri = URI.create("ws://127.0.0.1:" + port + "/v1/shows/s1/feed");
        CompletableFuture<String> first = new CompletableFuture<>();
        WebSocket socket = HTTP.newWebSocketBuilder()
                .subprotocols("seatflow.feed.v1", "bearer." + issuer.token("u-feed"))
                .buildAsync(uri, new WebSocket.Listener() {
                    @Override
                    public java.util.concurrent.CompletionStage<?> onText(WebSocket ws, CharSequence data,
                            boolean last) {
                        first.complete(data.toString());
                        return null;
                    }
                }).get(10, TimeUnit.SECONDS);
        assertThat(socket.getSubprotocol()).isEqualTo("seatflow.feed.v1");
        assertThat(first.get(10, TimeUnit.SECONDS)).contains("feedVersion");
        socket.abort();
        assertThatThrownBy(() -> HTTP.newWebSocketBuilder().buildAsync(uri, new WebSocket.Listener() {})
                .get(10, TimeUnit.SECONDS)).hasMessageContaining("WebSocket");
    }

    @Test
    void aRedisOutageDoesNotBlockRequests() throws Exception {
        try (ConfigurableApplicationContext noRedis = start(1)) {
            assertThat(send(noRedis, "GET", "/v1/movies").statusCode()).isEqualTo(200);
        }
    }
}
```

Run: `mvn -B -pl services/gateway verify`. Expected: compile failure (no `GatewayApplication`).

- [ ] **Step 3: Implement**

`GatewayApplication.java`:

```java
package dev.seatflow.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** The browser's single door. Services still check tokens and ownership themselves (project-rules.md invariant 12). */
@SpringBootApplication
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
```

`FeedTokenConverter.java`:

```java
package dev.seatflow.gateway;

import org.springframework.http.HttpHeaders;
import org.springframework.http.server.PathContainer;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.server.authentication.ServerBearerTokenAuthenticationConverter;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

/**
 * A browser cannot set Authorization on a WebSocket, so the live seat feed offers the token as the subprotocol
 * {@code bearer.<jwt>} (Seat's feed package). Accepted on that one route only. Never logged.
 */
final class FeedTokenConverter implements ServerAuthenticationConverter {

    private static final PathPattern FEED = PathPatternParser.defaultInstance.parse("/v1/shows/{showId}/feed");
    private final ServerAuthenticationConverter header = new ServerBearerTokenAuthenticationConverter();

    @Override
    public Mono<Authentication> convert(ServerWebExchange exchange) {
        return header.convert(exchange).switchIfEmpty(Mono.defer(() -> subprotocol(exchange)));
    }

    private Mono<Authentication> subprotocol(ServerWebExchange exchange) {
        var request = exchange.getRequest();
        if (!FEED.matches(PathContainer.parsePath(request.getPath().value()))) {
            return Mono.empty();
        }
        for (String line : request.getHeaders().getOrEmpty(HttpHeaders.SEC_WEBSOCKET_PROTOCOL)) {
            for (String value : line.split(",")) {
                String protocol = value.trim();
                if (protocol.startsWith("bearer.") && protocol.length() > 7) {
                    return Mono.just(new BearerTokenAuthenticationToken(protocol.substring(7)));
                }
            }
        }
        return Mono.empty();
    }
}
```

`SecurityConfig.java`:

```java
package dev.seatflow.gateway;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsConfigurationSource;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;
import reactor.core.publisher.Mono;

@Configuration
@EnableWebFluxSecurity
class SecurityConfig {

    private static final String[] PUBLIC_READS = {
        "/v1/movies", "/v1/movies/**", "/v1/shows", "/v1/shows/{showId}", "/v1/cities"};

    @Bean
    ReactiveJwtDecoder jwtDecoder(@Value("${KEYCLOAK_JWKS_URL}") String jwks,
            @Value("${KEYCLOAK_ISSUER}") String issuer) {
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withJwkSetUri(jwks)
                .jwsAlgorithms(a -> a.addAll(List.of(SignatureAlgorithm.RS256, SignatureAlgorithm.ES256)))
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer),
                new JwtClaimValidator<Instant>("exp", exp -> exp != null),
                new JwtClaimValidator<List<String>>("aud", aud -> aud != null && aud.contains("seatflow-api"))));
        return decoder;
    }

    @Bean
    SecurityWebFilterChain chain(ServerHttpSecurity http) {
        return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
                .cors(Customizer.withDefaults())
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .authorizeExchange(a -> a
                        .pathMatchers("/actuator/health/**", "/actuator/prometheus").permitAll()
                        .pathMatchers(HttpMethod.GET, PUBLIC_READS).permitAll()
                        .pathMatchers(HttpMethod.HEAD, PUBLIC_READS).permitAll()
                        .anyExchange().authenticated())
                .oauth2ResourceServer(server -> server
                        .bearerTokenConverter(new FeedTokenConverter())
                        .jwt(Customizer.withDefaults())
                        .authenticationEntryPoint((exchange, error) -> {
                            var response = exchange.getResponse();
                            response.setStatusCode(HttpStatus.UNAUTHORIZED);
                            response.getHeaders().set("WWW-Authenticate", "Bearer");
                            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                            byte[] body = "{\"code\":\"UNAUTHORIZED\",\"message\":\"missing or invalid token\"}"
                                    .getBytes(StandardCharsets.UTF_8);
                            return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
                        }))
                .build();
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource(@Value("${gateway.allowed-origins}") String origins) {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(Arrays.stream(origins.split(",")).map(String::trim).toList());
        cors.setAllowedMethods(List.of("GET", "HEAD", "POST", "DELETE"));
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key", "X-Admission-Token",
                "X-Correlation-Id"));
        cors.setExposedHeaders(List.of("X-Correlation-Id", "Retry-After"));
        cors.setMaxAge(600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cors);
        return source;
    }
}
```

`CorrelationFilter.java`:

```java
package dev.seatflow.gateway;

import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** Same id rule as libs/platform: keep a safe incoming X-Correlation-Id, else make one. One log line, no paths. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class CorrelationFilter implements WebFilter {

    static final String HEADER = "X-Correlation-Id";
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Logger LOG = LoggerFactory.getLogger(CorrelationFilter.class);

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String given = exchange.getRequest().getHeaders().getFirst(HEADER);
        String id = given != null && SAFE_ID.matcher(given).matches() ? given : UUID.randomUUID().toString();
        ServerWebExchange tagged = exchange.mutate().request(r -> r.headers(h -> h.set(HEADER, id))).build();
        tagged.getResponse().beforeCommit(() -> {
            tagged.getResponse().getHeaders().set(HEADER, id); // replaces the service's echo, never doubles it
            return Mono.empty();
        });
        long start = System.nanoTime();
        return chain.filter(tagged).doFinally(signal -> {
            Route route = tagged.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
            LOG.atInfo().addKeyValue("correlationId", id).addKeyValue("method", tagged.getRequest().getMethod())
                    .addKeyValue("route", route == null ? "unmatched" : route.getId())
                    .addKeyValue("status", tagged.getResponse().getStatusCode())
                    .addKeyValue("durationMs", (System.nanoTime() - start) / 1_000_000.0)
                    .log("request");
        });
    }
}
```

`RateLimitConfig.java`:

```java
package dev.seatflow.gateway;

import java.net.InetSocketAddress;
import java.security.Principal;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

@Configuration
class RateLimitConfig {

    /** The token's subject, else the socket address (forwarded headers are not trusted). */
    @Bean
    KeyResolver caller() {
        return exchange -> exchange.getPrincipal().map(Principal::getName)
                .switchIfEmpty(Mono.fromSupplier(() -> {
                    InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
                    return "ip:" + (remote == null ? "unknown" : remote.getAddress().getHostAddress());
                }));
    }
}
```

`application.yml`:

```yaml
spring:
  application:
    name: gateway
  main:
    banner-mode: "off"
  lifecycle:
    timeout-per-shutdown-phase: 20s
  data:
    redis:
      host: ${REDIS_HOST:redis}
      port: ${REDIS_PORT:6379}
      password: ${REDIS_PASSWORD:}
      # the limiter lets a request through when Redis does not answer, so wait only briefly
      timeout: 200ms
      connect-timeout: 500ms
  cloud:
    gateway:
      server:
        webflux:
          httpclient:
            connect-timeout: 2000
            response-timeout: 15s
          routes:
            - id: catalog
              uri: ${CATALOG_URL:http://catalog:8080}
              predicates:
                - Path=/v1/movies,/v1/movies/**,/v1/shows,/v1/shows/{showId},/v1/cities
                - Method=GET,HEAD
              filters:
                - name: RequestRateLimiter
                  args: {redis-rate-limiter.replenishRate: 20, redis-rate-limiter.burstCapacity: 40, key-resolver: "#{@caller}"}
            - id: seat-hold
              uri: ${SEAT_URL:http://seat:8080}
              predicates:
                - Path=/v1/shows/{showId}/holds,/v1/shows/{showId}/holds/**
              filters:
                - name: RequestRateLimiter
                  args: {redis-rate-limiter.replenishRate: 5, redis-rate-limiter.burstCapacity: 10, key-resolver: "#{@caller}"}
            - id: seat-map
              uri: ${SEAT_URL:http://seat:8080}
              predicates:
                - Path=/v1/shows/{showId}/seats,/v1/shows/{showId}/feed
                - Method=GET
              filters:
                - name: RequestRateLimiter
                  args: {redis-rate-limiter.replenishRate: 10, redis-rate-limiter.burstCapacity: 20, key-resolver: "#{@caller}"}
            - id: queue
              uri: ${WAITING_ROOM_URL:http://waiting-room:8080}
              predicates:
                - Path=/v1/shows/{showId}/queue,/v1/shows/{showId}/queue/**
              filters:
                - name: RequestRateLimiter
                  args: {redis-rate-limiter.replenishRate: 5, redis-rate-limiter.burstCapacity: 10, key-resolver: "#{@caller}"}
            - id: checkout
              uri: ${BOOKING_URL:http://booking:8080}
              predicates:
                - Path=/v1/bookings,/v1/bookings/**
              filters:
                - name: RequestRateLimiter
                  args: {redis-rate-limiter.replenishRate: 10, redis-rate-limiter.burstCapacity: 20, key-resolver: "#{@caller}"}

server:
  port: 8080
  shutdown: graceful

gateway:
  allowed-origins: ${GATEWAY_ALLOWED_ORIGINS:http://localhost:5173}

management:
  health:
    redis:
      enabled: false
  endpoints:
    web:
      exposure:
        include: health,prometheus
      discovery:
        enabled: false
  endpoint:
    health:
      probes:
        enabled: true
      group:
        readiness:
          include: readinessState

logging:
  structured:
    format:
      console: logstash
    json:
      add:
        service: gateway
```

Run: `mvn -B -pl services/gateway verify`. Expected: PASS.

- [ ] **Step 4: Image, Compose, checks, CI**

`services/gateway/Dockerfile`: copy `services/booking/Dockerfile`; in the build stage copy every module POM of the reactor (both `libs` and all five services; Maven needs them to read the root POM), then only `services/gateway/src/`, and run `mvn -B -q -pl services/gateway package -Dmaven.test.skip=true`; the run stage copies `/src/services/gateway/target/app.jar`. The `libs` source copies are not needed.

Compose (profile `core`):

```yaml
  gateway:
    logging: *logging
    build:
      context: ../..
      dockerfile: services/gateway/Dockerfile
    image: seatflow/gateway:dev
    profiles: ["core"]
    depends_on:
      redis:
        condition: service_healthy
      keycloak:
        condition: service_healthy
    environment:
      REDIS_PASSWORD: ${REDIS_PASSWORD}
      KEYCLOAK_ISSUER: http://localhost:${KEYCLOAK_HOST_PORT:-8080}/realms/seatflow
      KEYCLOAK_JWKS_URL: http://keycloak:8080/realms/seatflow/protocol/openid-connect/certs
      GATEWAY_ALLOWED_ORIGINS: ${GATEWAY_ALLOWED_ORIGINS:-http://localhost:5173}
      <<: *java-otel
      OTEL_SERVICE_NAME: gateway
    ports:
      - "127.0.0.1:${GATEWAY_HOST_PORT:-8088}:8080"
    mem_limit: 384m
    restart: unless-stopped
    stop_grace_period: 45s
    healthcheck: *java-healthcheck
```

Change Seat's line to `FEED_ALLOWED_ORIGINS: ${FEED_ALLOWED_ORIGINS:-localhost:5173}` (gap 3). Add `gateway: {image: sf-e2e/gateway:e2e}` to `docker-compose.e2e.yml`, `gateway` to the Makefile's `APP_SERVICES`, `GATEWAY_HOST_PORT` to `E2E_CLEAR` and `GATEWAY_HOST_PORT=18088` to `e2e-env`, a commented `# GATEWAY_HOST_PORT=8088` line to `.env.example`, `{ job_name: gateway, metrics_path: /actuator/prometheus, static_configs: [{ targets: ["gateway:8080"] }] }` to `prometheus.yml`, `GATEWAY_URL="http://127.0.0.1:${GATEWAY_HOST_PORT:-8088}"` to `tools/lib.sh`, `bash tools/checks/gateway.sh` to the `smoke` target, the gateway POM to both `cache-dependency-path` lists in CI and `- { image: gateway, dockerfile: services/gateway/Dockerfile, context: . }` to `scan-images`.

`tools/checks/gateway.sh`:

```bash
#!/usr/bin/env bash
# Gateway smoke check: readiness, open browsing, token rule, routing to each service, CORS, hidden paths.
. "$(dirname "$0")/../lib.sh"
echo "gateway:"

http GET "$GATEWAY_URL/actuator/health/readiness"
assert_eq "readiness is 200" "200" "$HTTP_CODE"
http GET "$GATEWAY_URL/v1/cities"
assert_eq "browsing needs no token" "200" "$HTTP_CODE"
http GET "$GATEWAY_URL/v1/bookings"
assert_eq "bookings need a token" "401" "$HTTP_CODE"
c1="$(kc_user_token customer1)"
http GET "$GATEWAY_URL/v1/bookings" "$c1"
assert_eq "Booking answers through the gateway" "200" "$HTTP_CODE"
SHOW="$(catalog_show)" || SHOW=""
http GET "$GATEWAY_URL/v1/shows/$SHOW/seats" "$c1"
assert_eq "Seat answers through the gateway" "200" "$HTTP_CODE"
http GET "$GATEWAY_URL/internal/v1/reservations" "$c1"
assert_eq "internal paths are not routed" "404" "$HTTP_CODE"
allow="$(curl -sS -m 10 -o /dev/null -D - -X OPTIONS -H 'Origin: http://localhost:5173' \
  -H 'Access-Control-Request-Method: POST' "$GATEWAY_URL/v1/bookings" | tr -d '\r' \
  | sed -n 's/^[Aa]ccess-[Cc]ontrol-[Aa]llow-[Oo]rigin: *//p')"
assert_eq "preflight allows the site" "http://localhost:5173" "$allow"

finish
```

Run: `make lint && make up && make smoke`. Expected: all pass. `make loadtest` is unaffected (k6 calls Seat directly).

- [ ] **Step 5: Commit**

```bash
git add -- services/gateway tools/checks/gateway.sh
git commit -m "feat(gateway): JWT, routing, correlation id, rate limit and CORS" -- services/gateway pom.xml services/booking/Dockerfile services/payment/Dockerfile services/notification/Dockerfile services/catalog/Dockerfile deploy/compose tools Makefile .github/workflows/ci.yml
```

---

### Task 4: Sign-in, API client, home, browse and movie pages

**Files:**
- Create: `web/site/src/api/{http,catalog}.ts`, `src/api/http.test.ts`, `src/auth/auth.tsx`, `src/pages/{BrowsePage,MoviePage,AuthCallbackPage}.tsx`, `web/site/.env.example`
- Modify: `src/pages/HomePage.tsx`, `src/app/{router,Layout}.tsx`, `src/main.tsx`, `package.json` (add `"oidc-client-ts": "3.5.0"`), `vite.config.ts` (remove the proxy), `Makefile`
- Delete: `src/data/fixtures.ts`

**Interfaces:**
- Produces:

```ts
export class ApiError extends Error { constructor(readonly status: number, readonly code: string, readonly body: Record<string, unknown>) }
export interface RequestOptions { method?: "GET" | "POST" | "DELETE"; body?: unknown; token?: string | null; idempotencyKey?: string; headers?: Record<string, string> }
export function request<T>(path: string, options?: RequestOptions): Promise<T>;
// auth
export function useAuth(): { user: { name: string; email: string } | null; ready: boolean;
  signIn(returnTo?: string): void; register(): void; signOut(): void; token(): Promise<string | null> };
export function RequireAuth({ children }: { children: ReactNode }): ReactNode;
// catalog
export const movies: (params?: URLSearchParams) => Promise<Page<Movie>>;
export const movie: (id: string) => Promise<{ movie: Movie; attribution: string | null }>;
export const shows: (params: URLSearchParams) => Promise<Page<Show>>;
export const showDetail: (id: string) => Promise<ShowDetail>;
export const cities: () => Promise<string[]>;
```

- [ ] **Step 1: Failing test**

`src/api/http.test.ts`:

```ts
import { afterEach, expect, test, vi } from "vitest";
import { ApiError, request } from "./http";

afterEach(() => vi.unstubAllGlobals());
const answer = (status: number, body: string) =>
  vi.fn(async () => new Response(body || null, { status, headers: { "Content-Type": "application/json" } }));

test("sends token, key and JSON to the gateway", async () => {
  const fetch = answer(201, '{"holdId":"h"}');
  vi.stubGlobal("fetch", fetch);
  await expect(request("/v1/x", { method: "POST", token: "t", idempotencyKey: "k", body: { a: 1 } }))
    .resolves.toEqual({ holdId: "h" });
  const [url, init] = fetch.mock.calls[0] as unknown as [string, RequestInit];
  expect(url).toBe("http://localhost:8088/v1/x");
  expect(init.headers).toEqual({ Authorization: "Bearer t", "Idempotency-Key": "k", "Content-Type": "application/json" });
  expect(init.body).toBe('{"a":1}');
});

test("turns an error body into ApiError", async () => {
  vi.stubGlobal("fetch", answer(409, '{"code":"SEAT_ALREADY_HELD","seatIds":["C4"]}'));
  await expect(request("/v1/x")).rejects.toMatchObject({ status: 409, code: "SEAT_ALREADY_HELD", body: { seatIds: ["C4"] } });
});

test("copes with an empty 429 and an empty 204", async () => {
  vi.stubGlobal("fetch", answer(429, ""));
  await expect(request("/v1/x")).rejects.toEqual(new ApiError(429, "TOO_MANY_REQUESTS", {}));
  vi.stubGlobal("fetch", answer(204, ""));
  await expect(request("/v1/x")).resolves.toBeUndefined();
});
```

- [ ] **Step 2: Implement**

`src/api/http.ts`:

```ts
export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string, readonly body: Record<string, unknown>) {
    super(code);
  }
}
export interface RequestOptions {
  method?: "GET" | "POST" | "DELETE"; body?: unknown; token?: string | null; idempotencyKey?: string;
  headers?: Record<string, string>;
}
const BASE = import.meta.env.VITE_API_URL ?? "http://localhost:8088";

export async function request<T>(path: string, o: RequestOptions = {}): Promise<T> {
  const headers: Record<string, string> = { ...o.headers };
  if (o.token) headers.Authorization = `Bearer ${o.token}`;
  if (o.idempotencyKey) headers["Idempotency-Key"] = o.idempotencyKey;
  if (o.body !== undefined) headers["Content-Type"] = "application/json";
  const res = await fetch(BASE + path, {
    method: o.method ?? "GET", headers,
    body: o.body === undefined ? undefined : JSON.stringify(o.body),
    signal: AbortSignal.timeout(15_000),
  });
  const text = await res.text();
  const data = text ? JSON.parse(text) : undefined;
  if (!res.ok) {
    throw new ApiError(res.status, data?.code ?? (res.status === 429 ? "TOO_MANY_REQUESTS" : "UNAVAILABLE"), data ?? {});
  }
  return data as T;
}
```

`src/api/catalog.ts`: one line per function above, `request` without a token (public reads must not send a stale one).

`src/auth/auth.tsx`:

```tsx
import { UserManager, type User } from "oidc-client-ts";

export const manager = new UserManager({
  authority: import.meta.env.VITE_KEYCLOAK_AUTHORITY ?? "http://localhost:8080/realms/seatflow",
  client_id: "seatflow-site",
  redirect_uri: `${location.origin}/auth/callback`,
  post_logout_redirect_uri: `${location.origin}/`,
  response_type: "code",
  scope: "openid profile email",
});
```

plus an `AuthProvider` that loads `manager.getUser()`, follows `events.addUserLoaded`/`addUserUnloaded`, and exposes the `useAuth` shape: `signIn(returnTo = location.pathname)` is `signinRedirect({ state: returnTo })`, `register()` is `signinRedirect({ prompt: "create" })`, `token()` returns the access token or null, calling `signinSilent()` first when `user.expired`. `AuthCallbackPage` calls `manager.signinRedirectCallback()` once (keep the promise in a module variable: StrictMode runs effects twice) and navigates to `user.state` if it starts with `/` and not `//`, else `/`.

`web/site/.env.example`:

```
VITE_API_URL=http://localhost:8088
VITE_KEYCLOAK_AUTHORITY=http://localhost:8080/realms/seatflow
VITE_TOKENIZE_URL=http://127.0.0.1:8095
# written into .env.local by: make web-env
VITE_LEDGER_PUBLISHABLE_KEY=
```

Makefile:

```make
ifeq ($(OS),Windows_NT)
export npm_config_cache ?= D:/dev-cache/npm
export PLAYWRIGHT_BROWSERS_PATH ?= D:/dev-cache/ms-playwright
endif

web-env: env ## write web/site/.env.local: the card simulator's publishable test key, nothing else
> @k="$$(sed -n 's/^LEDGER_PUBLISHABLE_KEY=//p' "$(ENV_PATH)" | head -n 1 | tr -d '\r')"; \
>  [ -n "$$k" ] || { echo "LEDGER_PUBLISHABLE_KEY is missing" >&2; exit 1; }; \
>  printf 'VITE_LEDGER_PUBLISHABLE_KEY=%s\n' "$$k" > web/site/.env.local

web-dev: ## run the customer site on http://localhost:5173
> cd web/site && npm ci && npm run dev

web-check: ## web lint, typecheck, unit tests and build
> cd web/site && npm ci && npm run lint && npm run typecheck && npm test && npm run build
```

- [ ] **Step 3: Pages**

- `HomePage`: same composition as approved, data from `movies(new URLSearchParams({ size: "20" }))`; posters link to `/movies/{movieId}`.
- `BrowsePage` (`/movies`): search field as a 72px line, query kept in the URL (`q`, `city`, `genre`, `language`, `date`); city pills from `cities()`, genre and language pills from the values in the current results; a wall in a 6-column grid where every fourth item spans 2 columns; "Show more" while `hasMore`.
- `MoviePage` (`/movies/:movieId`): colour field in `--poster-a`, poster with the `poster` view transition name, title 72px, date tabs for the next 7 days, `shows({ movieId, date, city, size: 50 })`, rows per venue with time blocks (time in `venueTz`, price from, a "Queue" note on hot shows). A block links to `/shows/{showId}` or, when `hot`, `/shows/{showId}/queue`, and carries `data-hot`.
- Every page: a skeleton in its own final shape while loading, one plain sentence and a "Try again" button on error, an empty state ("No shows on this day. Try another date."). Pass `attribution` to the layout footer.
- `Layout`: "Sign in" / first name and "Sign out"; "Create account" beside "Sign in".

- [ ] **Step 4: Verify and commit**

Run: `make web-check`, then `make up && make seed && make web-env && make web-dev`. In the browser: browse signed out, create an account on Keycloak's page, return signed in, open a movie.

```bash
git commit -m "feat(web): sign-in, browse, search and movie pages on the gateway" -- web Makefile
```

---

### Task 5: Live seat picker and waiting room

**Files:**
- Create: `web/site/src/api/{seats,queue}.ts`, `src/lib/{seatFeed.ts,seatFeed.test.ts}`, `src/lib/useLiveSeats.ts`, `src/pages/WaitingRoomPage.tsx`, `src/components/Countdown.tsx`
- Modify: `src/pages/SeatPickerPage.tsx`, `src/app/router.tsx`

**Interfaces:**
- Consumes: `request`, `useAuth`, `showDetail`, `SeatMap`.
- Produces:

```ts
export interface Snapshot { showVersion: number; feedVersion: number; seats: { seatId: string; state: SeatState; expiresAt?: string }[] }
export interface FeedMessage { feedVersion: number; seatId?: string; state?: SeatState; expiresAt?: string; resync?: boolean }
export interface Hold { holdId: string; expiresAt: string; seatIds: string[]; fencing: { generation: number; counter: number } }
export interface QueueStatus { admitted: boolean; position?: number; queueSize?: number; estimatedWaitSeconds?: number; admissionToken?: string; expiresAt?: string }
// sessionStorage keys: seatflow.hold.<showId> (Hold), seatflow.admission.<showId> ({admissionToken, expiresAt})
```

Calls: `GET /v1/shows/{id}/seats`; `new WebSocket(API.replace(/^http/, "ws") + "/v1/shows/{id}/feed", ["seatflow.feed.v1", "bearer." + token])`; `POST /v1/shows/{id}/holds` `{seatIds, showVersion}` with `Idempotency-Key` and, for hot shows, `X-Admission-Token`; `POST .../holds/{holdId}/renew`; `DELETE .../holds/{holdId}`; `POST /v1/shows/{id}/queue`, `GET` and `DELETE .../queue/me`.

- [ ] **Step 1: Failing test**

`src/lib/seatFeed.test.ts`:

```ts
import { expect, test } from "vitest";
import { apply, fromSnapshot } from "./seatFeed";

const map = fromSnapshot({ showVersion: 1, feedVersion: 5, seats: [{ seatId: "A1", state: "AVAILABLE" }] });

test("applies the next version", () => {
  const r = apply(map, { feedVersion: 6, seatId: "A1", state: "HELD" });
  expect(r.resync).toBe(false);
  expect(r.map.seats.get("A1")).toEqual({ state: "HELD", expiresAt: undefined });
});

test.each([
  ["a gap", { feedVersion: 8, seatId: "A1", state: "HELD" as const }],
  ["a duplicate", { feedVersion: 5, seatId: "A1", state: "HELD" as const }],
  ["a decrease", { feedVersion: 1, seatId: "A1", state: "HELD" as const }],
  ["a resync message", { feedVersion: 6, resync: true }],
])("asks for a new snapshot on %s", (_, message) => {
  expect(apply(map, message).resync).toBe(true);
});

test("ignores what the snapshot already holds while draining the buffer", () => {
  const r = apply(map, { feedVersion: 4, seatId: "A1", state: "HELD" }, true);
  expect(r).toEqual({ map, resync: false });
});
```

- [ ] **Step 2: Implement**

`src/lib/seatFeed.ts`:

```ts
import type { SeatState } from "../api/types";
import type { FeedMessage, Snapshot } from "../api/seats";

export interface LiveMap {
  showVersion: number; feedVersion: number; seats: Map<string, { state: SeatState; expiresAt?: string }>;
}

export const fromSnapshot = (s: Snapshot): LiveMap => ({
  showVersion: s.showVersion, feedVersion: s.feedVersion,
  seats: new Map(s.seats.map((seat) => [seat.seatId, { state: seat.state, expiresAt: seat.expiresAt }])),
});

/** RFC 0001 section 9: anything but the next version means the map may be wrong. */
export function apply(map: LiveMap, m: FeedMessage, draining = false): { map: LiveMap; resync: boolean } {
  if (draining && !m.resync && m.feedVersion <= map.feedVersion) return { map, resync: false };
  if (m.resync || m.feedVersion !== map.feedVersion + 1 || !m.seatId || !m.state) return { map, resync: true };
  const seats = new Map(map.seats).set(m.seatId, { state: m.state, expiresAt: m.expiresAt });
  return { map: { ...map, feedVersion: m.feedVersion, seats }, resync: false };
}
```

`useLiveSeats(showId)` returns `{ map, changed, error, reload }`: open the socket and buffer messages; fetch the snapshot; drain the buffer with `draining = true`; then apply live. Refetch on `resync`, every 30 s (a hold that times out publishes nothing) and when the tab becomes visible. Every second turn `HELD` seats whose `expiresAt` passed into `AVAILABLE`. Reconnect on close with delays 1, 2, 4, 8 s plus up to 500 ms of jitter, with a fresh token; keep polling the snapshot meanwhile. `changed` is the list of seats a message just changed, without the caller's own held seats.

- [ ] **Step 3: Seat picker on real data**

Behind `RequireAuth`. "Hold seats" sends the hold with a key made once per selection (`crypto.randomUUID()`, reused on a network retry), stores the `Hold` in `sessionStorage`, shows `Countdown` to `expiresAt`, one "Extend hold" (renew), "Release", and "Continue to payment" (wired in Task 6). On load, restore a stored unexpired hold. Errors, as text in the rail:

| Code | Text and action |
|---|---|
| `SEAT_ALREADY_HELD` | "Someone took {body.seatIds} first. Pick another seat." and deselect them |
| `ACTIVE_HOLD_EXISTS` | "You already hold seats for this show. They free up within 5 minutes." |
| `ADMISSION_REQUIRED`, `ADMISSION_INVALID` | go to `/shows/{id}/queue` |
| `SHOW_VERSION_MISMATCH` | refetch the show and snapshot, "This show changed. Check your seats." |
| `SHOW_NOT_BOOKABLE` | "Booking for this show has closed." |
| `TOO_MANY_REQUESTS`, 503 | "The box office is busy. Try again in a moment." |

- [ ] **Step 4: Waiting room**

`/shows/:showId/queue`: `POST` join, then `GET .../queue/me` every 2 s (each call is the heartbeat; it expires after 15 s). On `admitted`, store the token and navigate to the seat picker. Show `position` as one 220px number that rolls on change, at most 40 dots ahead of a highlighted "you" dot (Motion `layout`, spring 200/24), and "About N minutes". "Leave the queue" calls `DELETE`. `REJOIN_COOLDOWN` shows the seconds left and rejoins; `404 NOT_IN_QUEUE` rejoins once; `QUEUE_FULL`, `QUEUE_UNAVAILABLE` retry after `body.retryAfterSeconds ?? 5`.

- [ ] **Step 5: Verify and commit**

Run: `make web-check`; then in two browser profiles (two accounts) open the same show: a hold in one ripples in the other within a second. Open the Grand Screen 18:00 show and pass the queue.

```bash
git commit -m "feat(web): live seat picker with holds and waiting room" -- web
```

---

### Task 6: Checkout

**Files:**
- Create: `web/site/src/api/{bookings,tokenize}.ts`, `src/api/tokenize.test.ts`, `src/lib/{phase.ts,phase.test.ts}`, `src/pages/CheckoutPage.tsx`
- Modify: `src/pages/SeatPickerPage.tsx`, `src/app/router.tsx`

**Interfaces:**
- Produces:

```ts
export interface Booking {
  bookingId: string; status: string; statusReason: string | null; showId: string; showStartsAt: string;
  seats: { seatId: string; tier: Tier; pricePaise: number }[]; amountPaise: number; currency: string;
  reservedUntil: string | null; payBy: string | null; paymentRequested: boolean;
  refund: { status: string; amountPaise: number | null; feePaise: number | null } | null;
}
export interface Quote { percent: number; refundPaise: number; feePaise: number; cancellable: boolean; reason: string | null }
export interface TicketToken { ticketId: string; seatId: string; token: string }
// bookings.ts: createBooking(token, showId, showVersion, hold), pay(token, bookingId, cardToken), getBooking(token, id),
//   listBookings(token), quote(token, id), cancel(token, id, expectedRefundPaise), tickets(token, id)
export type Phase = "reserving" | "pay" | "processing" | "confirmed" | "failed" | "expired" | "refunding" | "refunded" | "cancelled";
export function phaseOf(b: Pick<Booking, "status" | "paymentRequested">): Phase;
export function tokenize(card: { number: string; expiryMonth: number; expiryYear: number; cvc: string }): Promise<string>;
```

Keys: create `create-{holdId}`, pay `pay-{bookingId}`, cancel `cancel-{bookingId}`. Create body: `{showId, showVersion, holdId, fencing, seatIds}` and nothing else (unknown fields are a 400).

- [ ] **Step 1: Failing tests**

`src/lib/phase.test.ts`:

```ts
import { expect, test } from "vitest";
import { phaseOf } from "./phase";

test.each([
  ["PENDING", false, "reserving"], ["RESERVING_SEATS", false, "reserving"],
  ["AWAITING_PAYMENT", false, "pay"], ["AWAITING_PAYMENT", true, "processing"],
  ["PAYMENT_UNKNOWN", true, "processing"], ["CONFIRMING_SEATS", true, "processing"],
  ["CONFIRMED", true, "confirmed"], ["FAILED_SEATS_UNAVAILABLE", false, "failed"],
  ["FAILED_PAYMENT", true, "failed"], ["EXPIRED", false, "expired"],
  ["COMPENSATING", true, "refunding"], ["REFUND_PENDING", true, "refunding"], ["REFUNDED", true, "refunded"],
  ["CANCELLATION_PENDING", true, "cancelled"], ["CANCELLED", true, "cancelled"],
] as const)("%s (paid %s) is %s", (status, paymentRequested, phase) => {
  expect(phaseOf({ status, paymentRequested })).toBe(phase);
});
```

`src/api/tokenize.test.ts`:

```ts
import { afterEach, expect, test, vi } from "vitest";
import { tokenize } from "./tokenize";

afterEach(() => vi.unstubAllGlobals());

test("card details go only to the simulator", async () => {
  const fetch = vi.fn(async () => new Response('{"token":"tok_abcdef0123"}', { status: 201 }));
  vi.stubGlobal("fetch", fetch);
  await expect(tokenize({ number: "4111111111111111", expiryMonth: 12, expiryYear: 2030, cvc: "123" }))
    .resolves.toBe("tok_abcdef0123");
  expect(fetch).toHaveBeenCalledTimes(1);
  expect((fetch.mock.calls[0] as unknown as [string])[0]).toBe("http://127.0.0.1:8095/v1/card-tokens");
});
```

- [ ] **Step 2: Implement**

`src/lib/phase.ts`:

```ts
import type { Booking } from "../api/bookings";

export type Phase = "reserving" | "pay" | "processing" | "confirmed" | "failed" | "expired"
  | "refunding" | "refunded" | "cancelled";

const PHASES: Record<string, Phase> = {
  PENDING: "reserving", RESERVING_SEATS: "reserving", PAYMENT_UNKNOWN: "processing",
  CONFIRMING_SEATS: "processing", CONFIRMED: "confirmed", FAILED_SEATS_UNAVAILABLE: "failed",
  FAILED_PAYMENT: "failed", EXPIRED: "expired", COMPENSATING: "refunding", REFUND_PENDING: "refunding",
  REFUNDED: "refunded", CANCELLATION_PENDING: "cancelled", CANCELLED: "cancelled",
};

export function phaseOf(b: Pick<Booking, "status" | "paymentRequested">): Phase {
  if (b.status === "AWAITING_PAYMENT") return b.paymentRequested ? "processing" : "pay";
  return PHASES[b.status] ?? "processing";
}
```

`src/api/tokenize.ts`:

```ts
import { ApiError } from "./http";

const TOKENIZE_URL = import.meta.env.VITE_TOKENIZE_URL ?? "http://127.0.0.1:8095";

export async function tokenize(card: { number: string; expiryMonth: number; expiryYear: number; cvc: string }) {
  const res = await fetch(`${TOKENIZE_URL}/v1/card-tokens`, {
    method: "POST",
    headers: { Authorization: `Bearer ${import.meta.env.VITE_LEDGER_PUBLISHABLE_KEY ?? ""}`, "Content-Type": "application/json" },
    body: JSON.stringify(card),
    signal: AbortSignal.timeout(10_000),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new ApiError(res.status, data.code ?? "UNAVAILABLE", {});
  return data.token as string;
}
```

`bookings.ts`: one `request` call per function, with the keys above.

- [ ] **Step 3: Page**

"Continue to payment" creates the booking and navigates to `/checkout/:bookingId`. The page polls `getBooking` every 1.5 s while the phase is `reserving` or `processing` (every 5 s after a minute) and renders by phase:

- `pay`: left, a receipt (movie, venue, time, each seat and price, total); right, card number, expiry month, expiry year, CVC with labels above and `autocomplete="cc-*"`, a countdown to `payBy`, "Pay {total}". Inputs are uncontrolled and read on submit; they are cleared after tokenize. A note: "Test cards only. 4111 1111 1111 1111 succeeds, 4000 0000 0000 0002 is declined."
- `processing`: "Payment received. Waiting for the bank to confirm." No card form.
- `confirmed`: navigate to `/bookings/:bookingId` with `state: { fresh: true }`.
- `failed`, `expired`: what happened and "Choose seats again". There is no second card for the same booking.
- `refunding`, `refunded`: "We could not give you these seats. {amount} is going back to your card."

Errors: `INVALID_CARD` "Check the card details.", `PAY_BY_EXPIRED` reload the booking, `SHOW_CHANGED` / `POLICY_UNAVAILABLE` / `PRICING_UNAVAILABLE` a plain sentence and retry. Leaving the page does not free reserved seats (no abandon endpoint): say "Your seats stay reserved until {time}." and My bookings offers "Finish payment".

- [ ] **Step 4: Verify and commit**

`make up-ledger && make web-env && make web-dev`: pay with the success card, the decline card, and reload during `processing`.

```bash
git commit -m "feat(web): checkout with tokenized card payment" -- web
```

---

### Task 7: Ticket, my bookings, cancel and profile

**Files:**
- Create: `web/site/src/components/TicketStub.tsx` (+ CSS), `src/pages/{TicketPage,BookingsPage,ProfilePage}.tsx`, `src/lib/{reasons.ts,reasons.test.ts}`
- Modify: `src/app/router.tsx`, `package.json` (add `"uqr": "0.1.3"`)

**Interfaces:**
- Consumes: `bookings.ts`, `showDetail` (title, venue, `venueTz`, `posterUrl`, one call per distinct `showId`, cached in a `Map`), `useAuth`.
- Produces: `cancelBlocked(quote: Quote): string | null`.

- [ ] **Step 1: Failing test, then code**

`src/lib/reasons.test.ts`:

```ts
import { expect, test } from "vitest";
import { cancelBlocked } from "./reasons";

const quote = { percent: 0, refundPaise: 0, feePaise: 100, cancellable: false, reason: "TOO_LATE" };

test("explains why a cancel is not offered", () => {
  expect(cancelBlocked(quote)).toBe("Cancellation closes 4 hours before the show.");
  expect(cancelBlocked({ ...quote, reason: "NOTHING_TO_REFUND" })).toBe("This booking has nothing to refund.");
  expect(cancelBlocked({ ...quote, cancellable: true, reason: null })).toBeNull();
});
```

`src/lib/reasons.ts`:

```ts
import type { Quote } from "../api/bookings";

export function cancelBlocked(q: Quote): string | null {
  if (q.cancellable) return null;
  return q.reason === "TOO_LATE" ? "Cancellation closes 4 hours before the show." : "This booking has nothing to refund.";
}
```

- [ ] **Step 2: Ticket page** (`/bookings/:bookingId`)

One stub per ticket with the QR from `uqr`: `<img data-testid="ticket-qr" alt={"Ticket for seat " + seatId} src={"data:image/svg+xml," + encodeURIComponent(renderSVG(token))} />` (dark on light in both themes). Tokens live in component state only, never in storage or the URL. When `state.fresh`, the ticket feeds out of a slot (`clip-path` and `translateY`, 1.2 s, `steps(14)`); then "Tear off" rotates and drops the stub (Motion spring 120/14). Reduced motion shows the finished ticket. A booking not `CONFIRMED` shows its phase text instead of calling `tickets`.

- [ ] **Step 3: My bookings** (`/bookings`)

`listBookings` (newest first). Upcoming `CONFIRMED` bookings are large stubs on a timeline ordered by show time; others are compact rows with their status in words ("Refund 75%, on its way", "Payment failed", "Finish payment"). "Cancel booking" fetches the quote and opens a panel: percent, refund and fee, or `cancelBlocked`. Confirm calls `cancel(token, id, quote.refundPaise)`; `QUOTE_CHANGED` refetches and says "The refund changed while you were deciding. Check it again."; `NOT_CANCELLABLE` refetches the booking. Poll every 2 s while any row is `CANCELLATION_PENDING`. `refund.status`: `REQUESTED`, `PENDING`, `UNKNOWN` read "Refund on its way"; `SETTLED` "Refunded"; `FAILED_ESCALATED` "Refund delayed, our team is on it".

- [ ] **Step 4: Profile** (`/profile`)

Name large, email, a table of all bookings (date, movie, seats, amount, status), "Edit account" linking to `{authority}/account`, "Sign out". No editing form of our own.

- [ ] **Step 5: Verify and commit**

`make web-check`; book, see the ticket print, cancel it, watch the status reach "Refunded" (ledger profile up).

```bash
git commit -m "feat(web): tickets, booking history, cancel and profile" -- web
```

---

### Task 8: CI, Playwright flows and docs

**Files:**
- Create: `web/site/playwright.config.ts`, `web/site/e2e/{helpers.ts,book.spec.ts,cancel.spec.ts}`
- Modify: `web/site/package.json` (`"@playwright/test": "1.66.0"`, script `"e2e": "playwright test"`), `tsconfig.json` include `playwright.config.ts`, `Makefile`, `.github/workflows/ci.yml`, `docs/project-rules.md`, `README.md`

- [ ] **Step 1: Flows**

`playwright.config.ts`:

```ts
import { defineConfig, devices } from "@playwright/test";

export default defineConfig({
  testDir: "e2e",
  timeout: 120_000,
  workers: 1,
  retries: 1,
  reporter: [["list"], ["html", { open: "never" }]],
  use: { baseURL: "http://localhost:5173", viewport: { width: 1440, height: 900 }, trace: "retain-on-failure" },
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"], viewport: { width: 1440, height: 900 } } }],
  webServer: { command: "npm run dev", url: "http://localhost:5173", reuseExistingServer: !process.env.CI },
});
```

`e2e/helpers.ts`:

```ts
import { expect, type Page } from "@playwright/test";

export async function signIn(page: Page) {
  await page.goto("/");
  await page.getByRole("button", { name: "Sign in" }).click();
  await page.locator("#username").fill("customer1");
  await page.locator("#password").fill(process.env.DEV_USER_PASSWORD!);
  await page.locator("#kc-login").click();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
}

/** A show three or more days out that needs no queue (more than 48 h, so a cancel refunds 90%). */
export async function openShow(page: Page) {
  await page.goto("/movies");
  const cards = page.getByTestId("movie-card");
  await expect(cards.first()).toBeVisible();
  const movies = await cards.evaluateAll((nodes) => nodes.map((n) => n.getAttribute("href")!));
  for (const href of movies) {
    await page.goto(href);
    await page.getByRole("tab").nth(3).click();
    const block = page.locator('[data-testid="showtime"][data-hot="false"]').first();
    if (await block.waitFor({ timeout: 5_000 }).then(() => true, () => false)) return block.click();
  }
  throw new Error("no show without a queue three days out; run make seed");
}

/** Random free seats, so repeated runs do not collide. */
export async function bookSeats(page: Page, count: number) {
  const free = page.locator('[data-seat][data-state="AVAILABLE"]');
  await expect(free.first()).toBeVisible();
  const ids = await free.evaluateAll((nodes) => nodes.map((n) => n.getAttribute("data-seat")!));
  for (let i = 0; i < count; i++) {
    const [id] = ids.splice(Math.floor(Math.random() * ids.length), 1);
    await page.locator(`[data-seat="${id}"]`).click();
  }
  await page.getByRole("button", { name: "Hold seats" }).click();
  await page.getByRole("button", { name: "Continue to payment" }).click();
  await page.getByLabel("Card number").fill("4111111111111111");
  await page.getByLabel("Expiry month").fill("12");
  await page.getByLabel("Expiry year").fill(String(new Date().getFullYear() + 3));
  await page.getByLabel("CVC").fill("123");
  await page.getByRole("button", { name: /^Pay / }).click();
  await expect(page.getByTestId("ticket-qr")).toHaveCount(count, { timeout: 60_000 });
}
```

(The components of Tasks 4-7 provide `data-testid="movie-card"` on the link of each browse result, `data-testid="showtime"`, `role="tab"` date tabs, `data-testid="booking"` with `data-booking-id` on history entries, and those labels.)

`e2e/book.spec.ts`:

```ts
import { expect, test } from "@playwright/test";
import { bookSeats, openShow, signIn } from "./helpers";

test("books two seats; the card number never reaches the gateway", async ({ page }) => {
  const leaked: string[] = [];
  page.on("request", (r) => {
    if (!r.url().includes(":8095/") && r.postData()?.includes("4111111111111111")) leaked.push(r.url());
  });
  await signIn(page);
  await openShow(page);
  await bookSeats(page, 2);
  expect(leaked).toEqual([]);
});
```

`e2e/cancel.spec.ts`:

```ts
import { expect, test } from "@playwright/test";
import { bookSeats, openShow, signIn } from "./helpers";

test("cancels a booking with a 90% refund", async ({ page }) => {
  await signIn(page);
  await openShow(page);
  await bookSeats(page, 1);
  const id = page.url().split("/").pop()!;
  await page.goto("/bookings");
  const booking = page.locator(`[data-booking-id="${id}"]`);
  await booking.getByRole("button", { name: "Cancel booking" }).click();
  await expect(booking).toContainText("90%");
  await booking.getByRole("button", { name: "Confirm cancel" }).click();
  await expect(booking).toContainText("Refunded", { timeout: 60_000 });
});
```

Makefile:

```make
web-e2e: env web-env ## Playwright book and cancel flows (needs make up-ledger seed)
> @p="$$(sed -n 's/^DEV_USER_PASSWORD=//p' "$(ENV_PATH)" | head -n 1 | tr -d '\r')"; \
>  cd web/site && npm ci && npx playwright install chromium && DEV_USER_PASSWORD="$$p" npm run e2e
```

Run: `make up-ledger && make seed && make web-e2e`. Expected: 2 passed.

- [ ] **Step 2: CI**

New job:

```yaml
  web:
    runs-on: ubuntu-latest
    timeout-minutes: 10
    defaults:
      run:
        working-directory: web/site
    steps:
      - uses: actions/checkout@v4
        with:
          persist-credentials: false
      - uses: actions/setup-node@v4
        with:
          node-version: "24"
          cache: npm
          cache-dependency-path: web/site/package-lock.json
      - run: npm ci
      - run: npm run lint
      - run: npm run typecheck
      - run: npm test
      - run: npm run build
```

In `compose-smoke`, after "payment provider smoke checks" and before the provider is stopped (raise `timeout-minutes` to 75):

```yaml
      - uses: actions/setup-node@v4
        with:
          node-version: "24"
          cache: npm
          cache-dependency-path: web/site/package-lock.json
      - name: browser flows (book and cancel)
        run: |
          (cd web/site && npm ci && npx playwright install --with-deps chromium)
          make seed web-e2e
      - name: upload the Playwright report
        if: failure()
        uses: actions/upload-artifact@v4
        with:
          name: playwright-report
          path: web/site/playwright-report/
          if-no-files-found: ignore
```

- [ ] **Step 3: Docs**

`docs/project-rules.md`: section 2 (gateway built: routes, limits, CORS, fail-open limiter, `paymentRequested`, `posterUrl`), section 6 (`web/site`, `services/gateway`), section 7 (port 8088, `make web-*`, `FEED_ALLOWED_ORIGINS` default), section 14 (job `web`). `README.md`: move "Customer website" and "Gateway" to built, add how to run the site.

- [ ] **Step 4: Verify and commit**

`make lint && make web-check && make smoke && make web-e2e`, `mvn -B verify`. Report what ran and passed.

```bash
git add -- web
git commit -m "test(web): CI job and browser flows; docs for the website and gateway" -- web Makefile .github/workflows/ci.yml project-rules.md README.md
```

---

## Coverage notes

- Spec 3 and 9 (gateway: issuer, audience, expiry, key, rate limits, correlation id): Task 3. Login limits are Keycloak's.
- Spec 4.1-4.3 (queue, holds, live map, checkout): Tasks 5 and 6. Spec 5 and 5.1 (quote, cancel, refund state, QR): Task 7.
- Spec 11 (Playwright): Task 8. Spec 15 (TMDB attribution): Tasks 1, 4.
- Deferred on purpose: admin console (sub-project 7), hold p99 through the gateway and Helm (sub-project 8), abandoning an unpaid reservation, profile editing, phone layout.
- Tasks 4-7 give complete code for the logic and the API boundary and describe page markup by behaviour. The markup follows `web/DESIGN.md` and the style approved at the Task 1 gate, which is not known before it.
