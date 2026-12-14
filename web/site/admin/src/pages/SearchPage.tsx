import { type FormEvent, useState } from "react";
import { Link } from "react-router";
import { shows } from "../../../src/api/catalog";
import type { Show } from "../../../src/api/types";
import { Pills } from "../../../src/components/Pills";
import { RollingNumber } from "../../../src/components/RollingNumber";
import { Notice } from "../../../src/components/State";
import { EventCells } from "../EventCells";
import {
  type AuditItem, bookingOf, type Filter, FILTERS, HINTS, LISTS, pasteProblem, type Query, searchPath, showLabel, UUID,
} from "../lib/audit";
import { words } from "../lib/words";
import { useApi } from "../useApi";
import { RecentList } from "./RecentList";

interface Answer { items: AuditItem[]; nextAfterId?: number }
/**
 * `value` is what is typed; `asked` is what the results answer, so that "Load more" never mixes two searches.
 * Without results the tab shows its recent list and, for a show name, the upcoming shows that match.
 */
interface Search {
  filter: Filter; value: string;
  asked: { by: Query; value: string } | null; items: AuditItem[] | null; next?: number;
  matches: Show[] | null;
}

const empty = (filter: Filter): Search => ({ filter, value: "", asked: null, items: null, matches: null });

/* Kept in memory so that coming back from a trace shows the list; a customer id never reaches the address or storage. */
let last = empty("bookingId");

export function SearchPage() {
  const api = useApi();
  const [search, setSearch] = useState<Search>(last);
  const [problem, setProblem] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const show = (next: Search) => { last = next; setSearch(next); };

  async function run(by: Query, value: string, afterId?: number) {
    const { filter } = search;
    setProblem(null);
    setBusy(true);
    const before = (afterId && last.items) || [];
    if (!afterId) show({ ...last, asked: { by, value }, items: null, next: undefined });
    try {
      const answer = await api<Answer>(searchPath(by, value, afterId));
      // an answer to a search that was since replaced by another is dropped
      if (last.filter === filter && last.asked?.value === value) {
        show({ ...last, items: [...before, ...answer.items], next: answer.nextAfterId });
      }
    } catch (error) {
      setProblem(words(error));
    } finally {
      setBusy(false);
    }
  }

  async function findShows(name: string) {
    setProblem(null);
    setBusy(true);
    try {
      const page = await shows(new URLSearchParams({ q: name, size: "50" }));
      if (last.filter === "showId") show({ ...last, asked: null, items: null, matches: page.items });
    } catch (error) {
      setProblem(words(error));
    } finally {
      setBusy(false);
    }
  }

  const submit = (e: FormEvent) => {
    e.preventDefault();
    const value = search.value.trim();
    if (search.filter === "showId" && value && !UUID.test(value)) return void findShows(value);
    const wrong = pasteProblem(search.filter, value);
    if (wrong) return setProblem(wrong);
    void run(search.filter, value);
  };
  const back = () => { setProblem(null); show({ ...last, asked: null, items: null, next: undefined }); };
  const { asked, items, matches, filter } = search;

  return (
    <main className="admin">
      <h1>Audit search</h1>
      <form className="admin-bar" onSubmit={submit}>
        <Pills label="Search by" id="audit-filter" options={FILTERS} value={filter}
          onChange={(next) => { setProblem(null); show(empty(next as Filter)); }} />
        {/* autoComplete off: the browser must not remember a customer id */}
        <input type="search" aria-label={filter === "showId" ? "Movie name or show id" : "Id"}
          placeholder={filter === "showId" ? "Movie name or show id" : "Paste an id"} value={search.value} autoComplete="off" spellCheck={false}
          onChange={(e) => show({ ...search, value: e.target.value, matches: null })} />
        <button type="submit" className="button" disabled={busy}>Search</button>
      </form>
      {problem && <p className="admin-problem" role="alert">{problem}</p>}
      {!asked && <p className="admin-note">{HINTS[filter]} What you look at is recorded.</p>}
      {asked && <p><button type="button" className="button quiet small" onClick={back}>Back to the list</button></p>}
      {busy && !items && (
        <div className="admin-waiting" role="status" aria-label="Searching">
          <span className="skel" /><span className="skel" /><span className="skel" />
        </div>
      )}

      {!asked && matches && (
        <>
          <h2>Upcoming shows that match</h2>
          {matches.length === 0 ? <p>No upcoming show has that name. A past one may be in the list below.</p> : (
            <table>
              <thead><tr><th>Movie and show</th><th /></tr></thead>
              <tbody>
                {matches.map((s) => (
                  <tr key={s.showId}>
                    <td>{showLabel(s)}</td>
                    <td><button type="button" className="button quiet small" onClick={() => void run("showId", s.showId)}>Show events</button></td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </>
      )}
      {!asked && <RecentList key={filter} by={LISTS[filter]} narrow={search.value} onPick={(by, value) => void run(by, value)} />}

      {asked && items?.length === 0 && <Notice title="No events for that">{HINTS[filter]}</Notice>}
      {asked && !!items?.length && (
        <>
          <p className="admin-note">
            <RollingNumber text={String(items.length)} /> {items.length === 1 ? "row" : "rows"}, oldest first.
          </p>
          <table>
            <thead><tr><th>When</th><th>What</th><th>From</th><th>Who</th><th>Booking</th></tr></thead>
            <tbody>
              {items.map((item) => {
                const booking = bookingOf(item);
                return (
                  <tr key={item.id} className={item.kind === "GAP" ? "admin-gap" : undefined}>
                    <EventCells item={item} />
                    <td>
                      {booking && (
                        <>
                          <Link to={`/bookings/${booking}`} viewTransition>Trace</Link>{" "}
                          <Link to={`/bookings/${booking}/money`} viewTransition>Payment</Link>
                        </>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
          {search.next && <p><button type="button" className="button quiet" disabled={busy} onClick={() => void run(asked.by, asked.value, search.next)}>Load more</button></p>}
        </>
      )}
    </main>
  );
}
