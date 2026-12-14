import { type FormEvent, useState } from "react";
import { Link } from "react-router";
import { Pills } from "../../../src/components/Pills";
import { RollingNumber } from "../../../src/components/RollingNumber";
import { Notice } from "../../../src/components/State";
import { type AuditItem, bookingOf, type Filter, FILTERS, ID, searchPath, when } from "../lib/audit";
import { words } from "../lib/words";
import { useApi } from "../useApi";

interface Answer { items: AuditItem[]; nextAfterId?: number }
/** `value` is what is typed; `asked` is what the list below answers, so that "Load more" never mixes two searches. */
interface Search { filter: Filter; value: string; asked: string; items: AuditItem[] | null; next?: number }

const empty = (filter: Filter): Search => ({ filter, value: "", asked: "", items: null });

/* Kept in memory so that coming back from a trace shows the list; a customer id never reaches the address or storage. */
let last = empty("bookingId");

export function SearchPage() {
  const api = useApi();
  const [search, setSearch] = useState<Search>(last);
  const [problem, setProblem] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const show = (next: Search) => { last = next; setSearch(next); };

  async function run(afterId?: number) {
    const { filter } = search;
    const value = afterId ? search.asked : search.value.trim();
    setProblem(null);
    if (!ID.test(value)) return setProblem("Use letters, digits, dots, dashes and underscores only.");
    setBusy(true);
    const before = (afterId && search.items) || [];
    if (!afterId) show({ ...search, items: null, next: undefined });
    try {
      const answer = await api<Answer>(searchPath(filter, value, afterId));
      // an answer to a search that was since replaced by another kind is dropped
      if (last.filter === filter) {
        show({ ...last, asked: value, items: [...before, ...answer.items], next: answer.nextAfterId });
      }
    } catch (error) {
      setProblem(words(error));
    } finally {
      setBusy(false);
    }
  }
  const submit = (e: FormEvent) => { e.preventDefault(); void run(); };

  return (
    <main className="admin">
      <h1>Audit search</h1>
      <form className="admin-bar" onSubmit={submit}>
        <Pills label="Search by" id="audit-filter" options={FILTERS} value={search.filter}
          onChange={(filter) => { setProblem(null); show(empty(filter as Filter)); }} />
        {/* autoComplete off: the browser must not remember a customer id */}
        <input type="search" aria-label="Id" placeholder="Paste an id" value={search.value} autoComplete="off" spellCheck={false}
          onChange={(e) => show({ ...search, value: e.target.value })} />
        <button type="submit" className="button" disabled={busy}>Search</button>
      </form>
      {problem && <p className="admin-problem" role="alert">{problem}</p>}
      {busy && !search.items && (
        <div className="admin-waiting" role="status" aria-label="Searching">
          <span className="skel" /><span className="skel" /><span className="skel" />
        </div>
      )}
      {search.items?.length === 0 && <Notice title="Nothing recorded">Check the id and what you searched by.</Notice>}
      {!!search.items?.length && (
        <>
          <p className="admin-note">
            <RollingNumber text={String(search.items.length)} /> {search.items.length === 1 ? "row" : "rows"}, oldest first. Your searches are recorded too.
          </p>
          <table>
            <thead><tr><th>When</th><th>What</th><th>From</th><th>Who</th><th>Booking</th></tr></thead>
            <tbody>
              {search.items.map((item) => {
                const booking = bookingOf(item);
                const gap = item.kind === "GAP";
                return (
                  <tr key={item.id} className={gap ? "admin-gap" : undefined}>
                    <td className="num">{when(item.occurredAt)}</td>
                    <td>
                      <details>
                        <summary>{gap ? `Missing events ${item.aggregateSeq} to ${item.aggregateSeqTo}` : item.type}</summary>
                        <pre>{JSON.stringify(item.payload ?? {}, null, 2)}</pre>
                      </details>
                    </td>
                    <td>{item.producer}</td>
                    <td>{item.actor ? `${item.actor.role} ${item.actor.id}` : ""}</td>
                    <td>{booking && <Link to={`/bookings/${booking}`} viewTransition>Trace</Link>}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
          {search.next && <p><button type="button" className="button quiet" disabled={busy} onClick={() => void run(search.next)}>Load more</button></p>}
        </>
      )}
    </main>
  );
}
