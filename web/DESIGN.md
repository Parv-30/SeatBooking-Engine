# SeatFlow customer site: design direction

Design read (from the `design-taste-frontend` skill, section 0): a consumer ticket booking app for movie-goers, with a loud, warm, cinema-poster language, leaning toward Material 3 Expressive shape and motion ideas built in plain CSS.

Dials: DESIGN_VARIANCE 8, MOTION_INTENSITY 8, VISUAL_DENSITY 4.

The skill is written for landing pages and says multi-step product UI is out of its scope. We use its anti-generic rules and accessibility guardrails, not its page formulas. Owner decisions override it in three places: several accent colours (not one), desktop only (no mobile collapse), and no icon library (text labels carry every action).

## The one idea

The movie colours the room. The movie page and the seat map take two colours from the poster, so every film looks different and nothing looks like a template. Everything else stays quiet: ink, warm white, three fixed accents.

## Colour

| Token | Light | Dark | Use |
|---|---|---|---|
| `--paper` | `#FCFAF5` | `#121110` | page background |
| `--sunk` | `#F1EEE6` | `#1C1A18` | wells, rails |
| `--raised` | `#FFFDF8` | `#262320` | panels, ticket |
| `--ink` | `#151311` | `#FCFAF5` | text |
| `--muted` | `#5B5650` | `#B8B2A8` | secondary text |
| `--tomato` | `#FF5436` | same | primary action fill |
| `--lime` | `#C8F23C` | same | success, selected extras |
| `--sky` | `#66C7FF` | same | information, links as fill |
| `--on-accent` | `#151311` | `#151311` | the only text colour on an accent fill |
| `--tomato-text` | `#B82F14` | `#FF8A73` | accent-coloured text |
| `--sky-text` | `#005A8C` | `#8AD4FF` | accent-coloured text |

Rules:
- Accents are fills. Small text is never set in `--tomato`, `--lime` or `--sky` on the page background.
- No purple or violet anywhere. Poster colours with a hue between 245 and 325 degrees are moved out of that range before use.
- No gradient text, no glow, no glassmorphism, no pure black or pure white.
- Poster colours are exposed as `--poster-a` and `--poster-b`. They are lightened until ink text on them passes 4.5:1.
- Theme follows `prefers-color-scheme`, with a manual switch that sets `data-theme` on `<html>`. One theme per page, no inverted sections.

## Type

- Display: Bricolage Grotesque Variable (weights 200-800, optical size and width axes). Headlines 700-800, width 80-90% for very large settings.
- Body: Schibsted Grotesk Variable.
- Both self-hosted from `@fontsource-variable/*` (OFL-1.1). No Google Fonts link, no Inter.
- Scale in px: 112 (home feature title), 72 (movie title), 44 (section), 28, 20, 17 (body, line height 1.55), 14.
- Prices, times, countdowns and seat ids use `font-variant-numeric: tabular-nums`.

## Shape

Material 3 Expressive means shape carries meaning. One documented system:

| Thing | Resting | Hover or active |
|---|---|---|
| Buttons | full pill | radius 16px |
| Posters | `44px 12px 44px 12px` | `12px 44px 12px 44px` |
| Panels | `32px 32px 32px 8px` | none |
| Inputs | 12px | none |
| Showtime block | 24px | `24px 8px 24px 8px` |
| Ticket | 20px with two punched notches | none |

Seat tiers differ by shape and size as well as colour: Premium is an asymmetric leaf (`12px 3px 12px 3px`), Gold a soft square (7px), Silver a circle. State never relies on colour alone: selected is ink filled with its number in paper, held by someone else is hatched, sold is a faint outline with no number.

## Layout, page by page

No page repeats another's composition, and no page has three identical cards in a row. Desktop only: `min-width: 1100px`, content up to 1440px.

| Page | Composition |
|---|---|
| Home | One giant feature poster (7 of 12 columns) with its title overlapping the edge, two offset smaller posters, then a horizontal reel that slides as you scroll. |
| Browse and search | The search field is a 72px line of type. Filters are pill toggles. Results are a poster wall with alternating tall and short cells. |
| Movie | Full-width field in `--poster-a`, poster left, title huge. Showtimes are time blocks grouped in venue rows under date tabs. |
| Seat picker | Screen drawn as an arc in `--poster-b`, seat map centred, sticky order rail on the right. |
| Waiting room | Your position as one enormous number, a row of dots that shuffles forward, estimated wait below. |
| Checkout | Left: the order as a paper receipt. Right: card form and countdown. |
| Ticket | A printer slot at the top; the ticket feeds out of it, then can be torn off. |
| My bookings | Upcoming bookings as large ticket stubs on a vertical timeline, past ones as compact rows. |
| Profile | Name set large, email, a plain history table, a link to Keycloak account settings. |

Navigation is one line, 72px: wordmark "SeatFlow", Browse, My bookings, theme switch, sign in or the user's first name.

## Motion

Library: `motion` (MIT). Page transitions use the browser's View Transitions through React Router, not a library. Every entry below says what the movement tells the user.

| Where | Movement | Says | Settings | Reduced motion |
|---|---|---|---|---|
| Poster to movie or seat page | the poster grows into the header | you are still on the same film | view transition, 550ms, `cubic-bezier(.2,.9,.2,1)` | instant swap |
| Home scroll | feature poster drifts, reel slides | there is more to the right | `useScroll` + `useTransform` | static grid |
| Hover on poster, button, showtime | shape morphs | this is pressable | CSS `border-radius` 280ms | instant |
| Choose a seat | spring pop | your choice registered | stiffness 600, damping 18 | instant |
| Others take a seat | ripple spreads to neighbours | the room is live | 45ms per seat of distance, radius 3, 420ms | state changes only |
| Queue | dots shift forward, number rolls | you are moving | spring, stiffness 200, damping 24 | number only |
| Payment confirmed | ticket prints in steps | it is issued | 1.2s, `steps(14)` | shown at once |
| Tear off | stub rotates and drops | keep this part | spring, stiffness 120, damping 14 | no control shown |
| Home, first visit | posters unfold from shapes, title letters rise from cut-paper labels | the page has arrived | 0.8s to 1.2s, once per visit | shown at once |
| Home pointer | colour shapes shift in depth | the room has layers | springs, stiffness 60, damping 16 | still |
| Look at a hero poster | the shapes morph and take its colours | the movie colours the room | registered colour properties, 700ms | instant |
| Poster hover | tilts to the pointer with a sheen; the reel backing card fans out, the others dim | this one | spring 220/18 | no tilt |
| Title band | film titles drift, speed up and turn with scrolling, stop under the pointer | what else is on | the only ambient loop on the site | still |
| Scroll into reel, showtimes | posters open from a shape, showtime blocks drop in | new material | first visit only | shown at once |
| Section headings, footer wordmark | the letters widen as you scroll (width axis) | progress through the page | 75% to 100% | 90% / 100% fixed |
| Time block hover | the film's poster opens from the pointer | which film this is | `clip-path` 620ms | instant |
| City, nav pills | the pill slides to the choice | what is selected | shared layout spring | instant |
| Buttons | lean toward the pointer, a second colour floods in | pressable | spring 260/16 | still |
| Theme switch | the new theme opens as a circle from the button | you did that | view transition, 650ms | instant |
| Browse wall | posters tumble in once; filtering moves the rest to their new places | the same wall, narrowed | spring 190/20, layout | fade only |
| Search line | the line floods tomato and the words widen on focus | type here | 600ms | instant |
| Film page arrives | the colour field wipes open, shapes fly in, facts rise one by one | which film this is | under 1.3s | shown at once |
| Date tabs, city pills | the ink slides to the choice | which day you see | shared layout spring | instant |
| Loading | the page's own shapes, breathing | it is coming | 1.1s alternate | still |
| Seat page arrives | field wipes open, screen arc draws, rows rise from front to back | where the screen is | under 1.2s | shown at once |
| Seat hover | the seat and its neighbours lift | aim | CSS 240ms | instant |
| Choose a seat, extra | a ring closes on it and a copy flies to the order | it is in your order | 620ms | no copy |
| Total, countdown | digits roll | the number changed | 380ms | instant |
| Seats held | the rail turns lime and shapes scatter from the button, once | success | 1.1s | colour change only |

Rules: animate `transform`, `opacity`, `border-radius`, `clip-path`, colour and the display face's width axis. No scroll listeners, no scroll hijacking, no decorative loops except the one title band (the queue dots move only while waiting). Entrances play on the first visit only, so returning from a film finds the page in place for the poster to shrink back into. `MotionConfig reducedMotion="user"` plus a CSS `prefers-reduced-motion` block.

## Words

- Plain and short: "Hold seats", "Pay ₹500", "Cancel booking", "You are 214th in line".
- One label per action across the site.
- No em-dashes or en-dashes in visible text, no section eyebrows, no filler words such as "seamless" or "elevate".
- Errors say what happened and what to do: "Someone took C4 first. Pick another seat."

## Sign in and sign up

- These are Keycloak's own pages with the `seatflow` theme (`deploy/compose/keycloak/themes/seatflow`): sign in, create account, check your email, forgot and new password, used or expired link, error and sign out. No template is overridden, so a password never passes through SeatFlow code. The account page behind "Edit account" is another theme and is left as it is.
- The site's nav (wordmark, Browse, My bookings), then the home hero's composition: the title on cut-paper labels over flat shapes, one panel with the site's inputs and buttons, the huge wordmark at the foot. Information pages use their message as the title, one step smaller.
- They follow the system's colour scheme, not the site's switch (another origin). The site's JavaScript effects are not reproduced.
- Tokens and shapes are copied into `seatflow.css`; change them together with `web/site/src`. Wording is in `messages_en.properties`; keep titles short, a long one runs into the shapes.

## When the box office is silent

Under the dev server only: if nothing answers at the gateway's address, the pages show the sample catalogue and the navigation carries a "Sample listings" tag that asks again. A sample show's seat map can be looked at and picked from but not held, and it has no queue. A production build never shows made-up films: it says what did not load and offers "Try again". A gateway that answers with an error is shown as an error in both.

## Seats and the line

- The seat map waits for Seat's snapshot: the header and rail are up at once, the floor breathes until the map arrives. While the live feed is down, one line under the legend says the map may be a few seconds behind.
- Refusals are sentences in the order rail, never a dialog.
- A show in high demand is entered through the waiting room.

## Paying

- The receipt carries the film's colour across its head, lists each seat in its tier's shape and ends in a torn edge. It feeds in from the top; the till slides in beside it.
- The card fields are plain inputs with `autocomplete="cc-*"`, no names and no React state.
- Silence is never a failure: an unanswered booking or payment says so and offers to send the same request again. Only an answer from Booking says a payment did not go through, and then it says nothing was charged.
- Checkout and the booking page show the payment's journey as two lanes, SeatFlow above and Ledger (the payment provider) below. A step changes only on what the booking or the card service answered, never on a timer; what the API cannot tell apart is one step, and an unanswered or unknown step says so. The booking page shows the low version, with sentences only for steps that are not simply done. The mapping is `lib/journey.ts`.
- One booking takes one payment. There is no second card after a decline; the way on is "Choose seats again".

## Tickets and history

- A ticket is a stub in two parts: the code, which is kept, and a counterfoil below the punched line, which tears off. The code is dark on light in both themes.
- My bookings starts with what is not finished, then upcoming shows in show order, then everything else as rows. A row says where it stands in words; its colour only repeats that.
- Cancel shows the refund share, the amount and the fee as Booking quotes them, before the confirm button. The site does no sum of its own.
- A cancelled show is said plainly: the seat page says "This show was cancelled", and My bookings and checkout say "Show cancelled" with the full refund, never a fee. A cancel that cost a fee before the show was cancelled still reads as the customer's own.

## Attribution and images

Any page showing TMDB data shows the string the Catalog API returns in `attribution` in the footer: "This product uses the TMDB API but is not endorsed or certified by TMDB." A movie without a poster gets a generated typographic poster (title in the display face over large flat shapes in a hue derived from the title). No stock photos, no hand-drawn SVG illustrations.
