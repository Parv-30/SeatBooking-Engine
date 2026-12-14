import { useEffect, useState } from "react";
import { Link } from "react-router";
import { Failed, Notice } from "../../../src/components/State";
import { type Activity, type List, type Query, recentPath, when } from "../lib/audit";
import { useApi } from "../useApi";
import { useShowNames } from "../useShowNames";

const TITLES: Record<List, string> = {
  booking: "Latest bookings", show: "Shows with recent activity", customer: "Recent customers", request: "Recent requests",
};

interface Props {
  by: List;
  /** Text typed so far; the show list is narrowed to the names that contain it. */
  narrow?: string;
  onPick(filter: Query, value: string): void;
}

/** What there is to look at, newest first, so that nobody has to know an id. */
export function RecentList({ by, narrow = "", onPick }: Props) {
  const api = useApi();
  const [items, setItems] = useState<Activity[] | null>(null);
  const [failed, setFailed] = useState(false);
  const [round, setRound] = useState(0);
  const names = useShowNames(items?.map((i) => i.showId) ?? []);

  useEffect(() => {
    let live = true;
    api<{ items: Activity[] }>(recentPath(by)).then(
      (answer) => { if (live) setItems(answer.items); },
      () => { if (live) setFailed(true); },
    );
    return () => { live = false; };
  }, [api, by, round]);

  if (failed) return <Failed what="The list" onRetry={() => { setFailed(false); setRound(round + 1); }} />;
  if (!items) {
    return (
      <div className="admin-waiting" role="status" aria-label="Loading the list">
        <span className="skel" /><span className="skel" /><span className="skel" />
      </div>
    );
  }
  const show = (item: Activity) => (item.showId ? names.get(item.showId) ?? `Show ${item.showId.slice(0, 8)}` : "Show not known");
  const text = narrow.trim().toLowerCase();
  const rows = by === "show" && text ? items.filter((i) => show(i).toLowerCase().includes(text)) : items;
  if (items.length === 0) return <Notice title="Nothing has happened yet">Activity appears here as customers book.</Notice>;
  return (
    <>
      <h2>{TITLES[by]}</h2>
      {rows.length === 0 ? <p>None of them matches that name.</p> : (
        <table>
          <thead>
            <tr>
              <th>When</th>
              {by === "customer" && <th>Customer</th>}
              {by === "request" ? <th>First event</th> : <><th>Movie and show</th><th>Latest event</th></>}
              <th>{by === "booking" ? "Booking" : by === "request" ? "Request" : ""}</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {rows.map((item) => (
              <tr key={item.bookingId ?? item.showId ?? item.correlationId}>
                <td className="num">{when(item.occurredAt)}</td>
                {by === "customer" && <td className="num">{item.customer}</td>}
                {by !== "request" && <td>{show(item)}</td>}
                <td>{item.type}</td>
                <td className="num">{by === "booking" ? item.bookingId?.slice(0, 8) : by === "request" ? item.correlationId?.slice(0, 8) : ""}</td>
                <td>
                  {by === "booking" && (
                    <>
                      <Link to={`/bookings/${item.bookingId}`} viewTransition>Trace</Link>{" "}
                      <Link to={`/bookings/${item.bookingId}/money`} viewTransition>Payment</Link>
                    </>
                  )}
                  {by === "show" && <button type="button" className="button quiet small" onClick={() => onPick("showId", item.showId!)}>Show events</button>}
                  {by === "customer" && <button type="button" className="button quiet small" onClick={() => onPick("customerOfBooking", item.bookingId!)}>Show events</button>}
                  {by === "request" && <button type="button" className="button quiet small" onClick={() => onPick("correlationId", item.correlationId!)}>Show events</button>}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  );
}
