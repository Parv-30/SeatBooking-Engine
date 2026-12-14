import { useEffect, useState } from "react";
import { Link, useParams } from "react-router";
import { Notice } from "../../../src/components/State";
import { EventCells } from "../EventCells";
import type { AuditItem } from "../lib/audit";
import { words } from "../lib/words";
import { useApi } from "../useApi";

/** Audit's limit on a booking's timeline. */
const LIMIT = 500;

function Trace({ bookingId }: { bookingId: string }) {
  const api = useApi();
  const [items, setItems] = useState<AuditItem[] | null>(null);
  const [problem, setProblem] = useState<string | null>(null);
  const [round, setRound] = useState(0);

  useEffect(() => {
    let live = true;
    api<{ items: AuditItem[] }>(`/admin/v1/audit/bookings/${encodeURIComponent(bookingId)}/timeline`).then(
      (answer) => { if (live) setItems(answer.items); },
      (error) => { if (live) setProblem(words(error)); },
    );
    return () => { live = false; };
  }, [api, bookingId, round]);

  if (problem) {
    return (
      <Notice title="The trace did not load"
        action={<button type="button" className="button" onClick={() => { setProblem(null); setRound(round + 1); }}>Try again</button>}>
        {problem}
      </Notice>
    );
  }
  if (!items) {
    return (
      <div className="admin-waiting" role="status" aria-label="Loading the trace">
        <span className="skel" /><span className="skel" /><span className="skel" />
      </div>
    );
  }
  if (items.length === 0) return <Notice title="Nothing recorded">No event names this booking.</Notice>;
  return (
    <>
      {items.length === LIMIT && <p className="admin-problem">Only the first {LIMIT} rows are shown.</p>}
      <table>
        <thead><tr><th>When</th><th>What</th><th>From</th><th>Who</th><th>Follow</th></tr></thead>
        <tbody>
          {items.map((item) => (
            <tr key={item.id} className={item.kind === "GAP" ? "admin-gap" : undefined}>
              <EventCells item={item} />
              <td>
                {item.links && (
                  <>
                    <a href={item.links.trace} target="_blank" rel="noreferrer">Trace</a>{" "}
                    <a href={item.links.logs} target="_blank" rel="noreferrer">Logs</a>
                  </>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </>
  );
}

export function TracePage() {
  const { bookingId = "" } = useParams();
  return (
    <main className="admin">
      <Link to="/" viewTransition className="back">Back to search</Link>
      <h1>Booking trace</h1>
      <p className="admin-note num">{bookingId}</p>
      <p><Link to={`/bookings/${bookingId}/money`} viewTransition className="button quiet small">Payment and Ledger records</Link></p>
      {/* keyed, so one booking never shows another's rows */}
      <Trace key={bookingId} bookingId={bookingId} />
    </main>
  );
}
