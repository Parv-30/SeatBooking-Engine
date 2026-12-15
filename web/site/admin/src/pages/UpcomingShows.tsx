import { useEffect, useState } from "react";
import { Failed, Notice } from "../../../src/components/State";
import { dayName, timeOfDay } from "../../../src/lib/format";
import { dropDraft, takeDraft, useAuth } from "../auth";
import { words } from "../lib/words";
import { useApi } from "../useApi";

interface Listed { showId: string; movieTitle: string; venueName: string; screenName: string; venueTz: string; startsAt: string; cancelled: boolean }
/** The show whose cancel is being confirmed, kept across a repeat sign-in with the day it was picked on. */
export interface Cancelling { show: Listed; key: string; day: string }
export const CANCEL_DRAFT = "seatflow.admin.cancelShow";

const at = (show: Listed) => `${dayName(show.startsAt, show.venueTz)}, ${timeOfDay(show.startsAt, show.venueTz)}`;

/** The shows of one day that have not started, cancelled ones included, from Catalog's admin list. */
export function UpcomingShows({ day, onDay }: { day: string; onDay(day: string): void }) {
  const api = useApi();
  const { confirmed } = useAuth();
  const [round, setRound] = useState(0);
  // the answer is kept with what was asked for, so an older one is never shown under a newer choice
  const asked = `${day} ${round}`;
  const [answer, setAnswer] = useState<{ asked: string; items: Listed[] | null } | null>(null);
  const [chosen, setChosen] = useState<Cancelling | null>(() => takeDraft<Cancelling>(CANCEL_DRAFT));
  const [message, setMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  useEffect(() => dropDraft(CANCEL_DRAFT), []);

  useEffect(() => {
    if (!day) return;
    let live = true;
    api<Listed[]>(`/admin/v1/catalog/shows?date=${encodeURIComponent(day)}`).then(
      (items) => { if (live) setAnswer({ asked, items }); },
      () => { if (live) setAnswer({ asked, items: null }); },
    );
    return () => { live = false; };
  }, [api, asked, day]);

  const current = answer?.asked === asked ? answer : null;
  const items = current?.items;
  const pick = (next: string) => { setChosen(null); setMessage(null); onDay(next); };
  const ask = (show: Listed) => { setMessage(null); setChosen({ show, day, key: crypto.randomUUID() }); };

  async function cancel(draft: Cancelling) {
    setMessage(null);
    if (!(await confirmed("/shows", CANCEL_DRAFT, draft))) return;
    setBusy(true);
    try {
      await api(`/admin/v1/catalog/shows/${draft.show.showId}/cancel`, {
        method: "POST", idempotencyKey: draft.key, body: { reasonCode: "VENUE_CANCELLED" },
      });
      setChosen(null);
      setMessage(draft.show.cancelled ? "Sent again." : "Show cancelled. Every booking is being refunded in full.");
      setRound((n) => n + 1);
    } catch (error) {
      setMessage(words(error));
    } finally {
      setBusy(false);
    }
  }

  return (
    <section>
      <h2>Upcoming shows</h2>
      <p className="admin-bar">
        <label htmlFor="day">Day</label>
        <input id="day" type="date" value={day} onChange={(e) => pick(e.target.value)} />
        <button type="button" className="button quiet small" onClick={() => setRound(round + 1)}>Refresh</button>
      </p>
      {message && <p role="status">{message}</p>}
      {!day && <Notice title="Pick a day">The shows of that day are listed here.</Notice>}
      {day && !current && (
        <div className="admin-waiting" role="status" aria-label="Loading the shows">
          <span className="skel" /><span className="skel" /><span className="skel" />
        </div>
      )}
      {day && current && !items && <Failed what="The list of shows" onRetry={() => setRound(round + 1)} />}
      {day && items?.length === 0 && <Notice title="No shows here">Nothing is still to start on that day.</Notice>}
      {day && !!items?.length && (
        <table>
          <thead><tr><th>Starts (venue time)</th><th>Film</th><th>Screen</th><th>Cancel</th></tr></thead>
          <tbody>
            {items.map((show) => [
              <tr key={show.showId}>
                <td>{at(show)}</td>
                <td>{show.movieTitle}</td>
                <td>{show.venueName}, {show.screenName}</td>
                <td>
                  {show.cancelled && <span className="admin-problem">Cancelled </span>}
                  <button type="button" className="button quiet small" onClick={() => ask(show)}>
                    {show.cancelled ? "Send again" : "Cancel show"}
                  </button>
                </td>
              </tr>,
              chosen?.show.showId === show.showId && (
                <tr key={`${show.showId}-confirm`}>
                  <td colSpan={4}>
                    <div className="admin-panel" role="group" aria-label="Confirm the cancel">
                      <h3>{chosen.show.cancelled ? "Send the cancellation again for" : "Cancel"} {show.movieTitle}?</h3>
                      <p>{show.venueName}, {show.screenName}, {at(show)}.</p>
                      <p>
                        {chosen.show.cancelled
                          ? "The other services are told once more. Nobody is refunded twice."
                          : "Every buyer is refunded in full, with no fee. This cannot be undone."}
                      </p>
                      <p className="admin-bar admin-inline">
                        <button type="button" className="button small" disabled={busy} onClick={() => void cancel(chosen)}>
                          {chosen.show.cancelled ? "Send again" : "Cancel this show"}
                        </button>
                        <button type="button" className="button quiet small" disabled={busy} onClick={() => setChosen(null)}>
                          {chosen.show.cancelled ? "Close" : "Keep the show"}
                        </button>
                      </p>
                    </div>
                  </td>
                </tr>
              ),
            ])}
          </tbody>
        </table>
      )}
    </section>
  );
}
