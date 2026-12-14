import { useEffect, useState } from "react";
import { shows } from "../../../src/api/catalog";
import type { Page, Show } from "../../../src/api/types";
import { Failed, Notice } from "../../../src/components/State";
import { dayName, timeOfDay } from "../../../src/lib/format";
import { formatPaise } from "../../../src/lib/money";

/** The shows still on sale, soonest first, from Catalog's public read. */
export function UpcomingShows({ day, onDay }: { day: string; onDay(day: string): void }) {
  const [page, setPage] = useState(0);
  const [round, setRound] = useState(0);
  // the answer is kept with what was asked for, so an older one is never shown under a newer choice
  const asked = `${day} ${page} ${round}`;
  const [answer, setAnswer] = useState<{ asked: string; listing: Page<Show> | null } | null>(null);

  useEffect(() => {
    let live = true;
    const params = new URLSearchParams({ page: String(page), size: "20" });
    if (day) params.set("date", day);
    shows(params).then(
      (listing) => { if (live) setAnswer({ asked, listing }); },
      () => { if (live) setAnswer({ asked, listing: null }); },
    );
    return () => { live = false; };
  }, [asked, day, page]);

  const current = answer?.asked === asked ? answer : null;
  const listing = current?.listing;
  const pick = (next: string) => { setPage(0); onDay(next); };

  return (
    <section>
      <h2>On sale</h2>
      <p className="admin-bar">
        <label htmlFor="day">Day</label>
        <input id="day" type="date" value={day} onChange={(e) => pick(e.target.value)} />
        {day && <button type="button" className="button quiet small" onClick={() => pick("")}>All days</button>}
        <button type="button" className="button quiet small" onClick={() => setRound(round + 1)}>Refresh</button>
      </p>
      {!current && (
        <div className="admin-waiting" role="status" aria-label="Loading the shows">
          <span className="skel" /><span className="skel" /><span className="skel" />
        </div>
      )}
      {current && !listing && <Failed what="The list of shows" onRetry={() => setRound(round + 1)} />}
      {listing?.items.length === 0 && <Notice title="No shows here">{day ? "Nothing is on sale on that day." : "Nothing is on sale."}</Notice>}
      {!!listing?.items.length && (
        <table>
          <thead><tr><th>Starts (venue time)</th><th>Film</th><th>Screen</th><th>Tickets</th><th>Waiting room</th></tr></thead>
          <tbody>
            {listing.items.map((show) => (
              <tr key={show.showId}>
                <td>{dayName(show.startsAt, show.venueTz)}, {timeOfDay(show.startsAt, show.venueTz)}</td>
                <td>{show.movieTitle}</td>
                <td>{show.city}, {show.venueName}, {show.screenName}</td>
                <td className="num">{formatPaise(show.minPricePaise)} to {formatPaise(show.maxPricePaise)}</td>
                <td>{show.hot ? "Yes" : "No"}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {(page > 0 || listing?.hasMore) && (
        <p>
          {page > 0 && <button type="button" className="button quiet small" onClick={() => setPage(page - 1)}>Earlier</button>}{" "}
          {listing?.hasMore && <button type="button" className="button quiet small" onClick={() => setPage(page + 1)}>Later</button>}
        </p>
      )}
    </section>
  );
}
