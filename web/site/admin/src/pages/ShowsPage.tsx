import { type FormEvent, useEffect, useState } from "react";
import { movies } from "../../../src/api/catalog";
import type { Movie } from "../../../src/api/types";
import { Failed } from "../../../src/components/State";
import { dropDraft, takeDraft, useAuth } from "../auth";
import { toPaise, zonedIso } from "../lib/show";
import { words } from "../lib/words";
import { useApi } from "../useApi";
import { CANCEL_DRAFT, type Cancelling, UpcomingShows } from "./UpcomingShows";

interface Screen { screenId: string; screenName: string; venueName: string; city: string; timezone: string; tiers: string[] }
interface Draft { movieId: string; screenId: string; local: string; hot: boolean; prices: Record<string, string>; key: string }
const DRAFT = "seatflow.admin.show";
const TIERS = ["PREMIUM", "GOLD", "SILVER"];
const fresh = (): Draft => ({ movieId: "", screenId: "", local: "", hot: false, prices: {}, key: crypto.randomUUID() });

/* Every film with a show on sale: the list comes in pages of at most 50. */
async function allFilms(): Promise<Movie[]> {
  const films: Movie[] = [];
  for (let page = 0; page < 10; page++) {
    const answer = await movies(new URLSearchParams({ page: String(page), size: "50" }));
    films.push(...answer.items);
    if (!answer.hasMore) break;
  }
  return films;
}

export function ShowsPage() {
  const api = useApi();
  const { confirmed } = useAuth();
  const [choices, setChoices] = useState<{ films: Movie[]; screens: Screen[] } | null>(null);
  const [failed, setFailed] = useState(false);
  const [round, setRound] = useState(0);
  const [draft, setDraft] = useState<Draft>(() => takeDraft<Draft>(DRAFT) ?? fresh());
  const [message, setMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [day, setDay] = useState(() => takeDraft<Cancelling>(CANCEL_DRAFT)?.day ?? new Intl.DateTimeFormat("en-CA").format(new Date()));
  const [added, setAdded] = useState(0);
  useEffect(() => dropDraft(DRAFT), []);

  useEffect(() => {
    let live = true;
    Promise.all([allFilms(), api<Screen[]>("/admin/v1/catalog/screens")]).then(
      ([films, screens]) => { if (live) { setChoices({ films, screens }); setFailed(false); } },
      () => { if (live) setFailed(true); },
    );
    return () => { live = false; };
  }, [api, round]);

  const screen = choices?.screens.find((s) => s.screenId === draft.screenId);
  const tiers = [...(screen?.tiers ?? [])].sort((a, b) => TIERS.indexOf(a) - TIERS.indexOf(b));
  // a changed form is a new request, so it gets a new key
  const change = (more: Partial<Draft>) => setDraft({ ...draft, ...more, key: crypto.randomUUID() });

  async function add(e: FormEvent) {
    e.preventDefault();
    if (!screen) return;
    const prices = Object.fromEntries(tiers.map((tier) => [tier, toPaise(draft.prices[tier] ?? "")]));
    if (Object.values(prices).includes(null)) return setMessage("Give a price for every tier.");
    setMessage(null);
    if (!(await confirmed("/shows", DRAFT, draft))) return;
    setBusy(true);
    try {
      await api("/admin/v1/catalog/shows", {
        method: "POST", idempotencyKey: draft.key,
        body: { movieId: draft.movieId, screenId: draft.screenId, hot: draft.hot, prices, startsAt: zonedIso(draft.local, screen.timezone) },
      });
      setDraft(fresh());
      setDay(draft.local.slice(0, 10));
      setAdded((n) => n + 1);
      setMessage("Show added. It is on sale in a few seconds.");
    } catch (error) {
      setMessage(words(error));
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="admin">
      <h1>Shows</h1>
      <p className="admin-note">A show on sale cannot be changed. Cancelling it refunds every booking in full.</p>
      {message && <p role="status">{message}</p>}
      {failed && <Failed what="The films and screens" onRetry={() => setRound(round + 1)} />}
      {!failed && !choices && (
        <div className="admin-waiting" role="status" aria-label="Loading films and screens">
          <span className="skel" /><span className="skel" />
        </div>
      )}
      {!failed && choices && (
        <form className="admin-panel admin-form" onSubmit={(e) => void add(e)}>
          <label htmlFor="film">Film</label>
          <select id="film" required value={draft.movieId} onChange={(e) => change({ movieId: e.target.value })}>
            <option value="">Choose a film</option>
            {choices.films.map((m) => <option key={m.movieId} value={m.movieId}>{m.title}</option>)}
          </select>
          <label htmlFor="screen">Screen</label>
          <select id="screen" required value={draft.screenId} onChange={(e) => change({ screenId: e.target.value, prices: {} })}>
            <option value="">Choose a screen</option>
            {choices.screens.map((s) => <option key={s.screenId} value={s.screenId}>{s.city}, {s.venueName}, {s.screenName}</option>)}
          </select>
          <label htmlFor="start">Starts (venue time)</label>
          <input id="start" type="datetime-local" required value={draft.local} onChange={(e) => change({ local: e.target.value })} />
          <label htmlFor="hot">High demand (waiting room)</label>
          <span><input id="hot" type="checkbox" checked={draft.hot} onChange={(e) => change({ hot: e.target.checked })} /></span>
          {tiers.flatMap((tier) => [
            <label key={`${tier}-label`} htmlFor={tier}>{tier[0] + tier.slice(1).toLowerCase()} price in rupees</label>,
            <input key={tier} id={tier} required inputMode="decimal" value={draft.prices[tier] ?? ""}
              onChange={(e) => change({ prices: { ...draft.prices, [tier]: e.target.value } })} />,
          ])}
          <span />
          <span><button type="submit" className="button" disabled={busy}>Add show</button></span>
        </form>
      )}
      <UpcomingShows key={added} day={day} onDay={setDay} />
    </main>
  );
}
