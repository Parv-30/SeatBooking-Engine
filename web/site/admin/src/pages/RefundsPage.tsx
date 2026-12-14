import { useEffect, useState } from "react";
import { Link } from "react-router";
import { Failed, Notice } from "../../../src/components/State";
import { formatPaise } from "../../../src/lib/money";
import { dropDraft, takeDraft, useAuth } from "../auth";
import { when } from "../lib/audit";
import { words } from "../lib/words";
import { useApi } from "../useApi";

interface Refund { refundId: string; bookingId: string; status: string; amountPaise: number; reason: string | null; createdAt: string; escalatedAt: string | null }
interface Listing { items: Refund[]; page: number; hasMore: boolean }
interface Chosen { refundId: string; reasonCode: string; key: string }

const REASONS = [{ code: "PROVIDER_FIXED", label: "The provider fixed it" }, { code: "CARD_ISSUE_FIXED", label: "Card issue resolved" }, { code: "OPERATOR_CHECKED", label: "Checked by hand" }];
const DRAFT = "seatflow.admin.retry";
const STUCK = "FAILED_ESCALATED";
const STATUS: Record<string, string> = { REQUESTED: "Requested", PENDING: "With the provider", UNKNOWN: "Answer not known yet", SETTLED: "Refunded", [STUCK]: "Stuck, needs a person" };

export function RefundsPage() {
  const api = useApi();
  const { confirmed } = useAuth();
  const [listing, setListing] = useState<Listing | null>(null);
  const [page, setPage] = useState(0);
  const [failed, setFailed] = useState(false);
  const [round, setRound] = useState(0);
  const [chosen, setChosen] = useState<Chosen | null>(() => takeDraft<Chosen>(DRAFT));
  const [message, setMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  useEffect(() => dropDraft(DRAFT), []);

  useEffect(() => {
    let live = true;
    api<Listing>(`/admin/v1/refunds?page=${page}`).then(
      (answer) => { if (live) { setListing(answer); setFailed(false); } },
      () => { if (live) setFailed(true); },
    );
    return () => { live = false; };
  }, [api, page, round]);

  async function retry(draft: Chosen) {
    setMessage(null);
    if (!(await confirmed("/refunds", DRAFT, draft))) return;
    setBusy(true);
    try {
      await api(`/admin/v1/refunds/${draft.refundId}/retry`, {
        method: "POST", body: { reasonCode: draft.reasonCode }, idempotencyKey: draft.key,
      });
      setChosen(null);
      setMessage("Retry started. The list updates when the provider answers.");
      setRound((n) => n + 1);
    } catch (error) {
      setMessage(words(error));
    } finally {
      setBusy(false);
    }
  }

  const turn = (to: number) => { setListing(null); setChosen(null); setPage(to); };
  const items = listing?.items;

  return (
    <main className="admin">
      <h1>Refunds</h1>
      <p className="admin-note">Stuck ones come first, then the newest.</p>
      {message && <p role="status">{message}</p>}
      {failed && <Failed what="The list" onRetry={() => setRound(round + 1)} />}
      {!failed && !items && (
        <div className="admin-waiting" role="status" aria-label="Loading the list">
          <span className="skel" /><span className="skel" /><span className="skel" />
        </div>
      )}
      {!failed && items?.length === 0 && <Notice title="No refunds yet">A refund appears here when a booking is cancelled or could not be completed.</Notice>}
      {!failed && !!items?.length && (
        <table>
          <thead><tr><th>Requested</th><th>Booking</th><th>Amount</th><th>Status</th><th>Look at</th><th>Retry</th></tr></thead>
          <tbody>
            {items.map((item) => (
              <tr key={item.refundId}>
                <td className="num">{when(item.createdAt)}</td>
                <td className="num">{item.bookingId.slice(0, 8)}</td>
                <td className="num">{formatPaise(item.amountPaise)}</td>
                <td className={item.status === STUCK ? "admin-problem" : undefined}>
                  {STATUS[item.status] ?? item.status}
                  {item.status === STUCK && item.reason && <><br />{item.reason}{item.escalatedAt && `, since ${when(item.escalatedAt)}`}</>}
                </td>
                <td>
                  <Link to={`/bookings/${item.bookingId}`} viewTransition>Trace</Link>{" "}
                  <Link to={`/bookings/${item.bookingId}/money`} viewTransition>Payment</Link>
                </td>
                <td>
                  {item.status !== STUCK ? null : chosen?.refundId === item.refundId ? (
                    <span className="admin-bar admin-inline">
                      {/* another reason is another request, so it gets another key */}
                      <select aria-label="Reason" value={chosen.reasonCode}
                        onChange={(e) => setChosen({ ...chosen, reasonCode: e.target.value, key: crypto.randomUUID() })}>
                        {REASONS.map((r) => <option key={r.code} value={r.code}>{r.label}</option>)}
                      </select>
                      <button type="button" className="button small" disabled={busy} onClick={() => void retry(chosen)}>Send retry</button>
                    </span>
                  ) : (
                    <button type="button" className="button quiet small"
                      onClick={() => setChosen({ refundId: item.refundId, reasonCode: REASONS[0].code, key: crypto.randomUUID() })}>
                      Retry
                    </button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {!failed && listing && (page > 0 || listing.hasMore) && (
        <p>
          {page > 0 && <button type="button" className="button quiet small" onClick={() => turn(page - 1)}>Newer</button>}{" "}
          {listing.hasMore && <button type="button" className="button quiet small" onClick={() => turn(page + 1)}>Older</button>}
        </p>
      )}
    </main>
  );
}
