import { useEffect, useState } from "react";
import { Link } from "react-router";
import { Failed, Notice } from "../../../src/components/State";
import { formatPaise } from "../../../src/lib/money";
import { dropDraft, takeDraft, useAuth } from "../auth";
import { when } from "../lib/audit";
import { words } from "../lib/words";
import { useApi } from "../useApi";

interface Escalated { refundId: string; bookingId: string; reason: string | null; escalatedAt: string | null; amountPaise: number }
interface Chosen { refundId: string; reasonCode: string; key: string }

const REASONS = [{ code: "PROVIDER_FIXED", label: "The provider fixed it" }, { code: "CARD_ISSUE_FIXED", label: "Card issue resolved" }, { code: "OPERATOR_CHECKED", label: "Checked by hand" }];
const DRAFT = "seatflow.admin.retry";

export function RefundsPage() {
  const api = useApi();
  const { confirmed } = useAuth();
  const [items, setItems] = useState<Escalated[] | null>(null);
  const [failed, setFailed] = useState(false);
  const [round, setRound] = useState(0);
  const [chosen, setChosen] = useState<Chosen | null>(() => takeDraft<Chosen>(DRAFT));
  const [message, setMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  useEffect(() => dropDraft(DRAFT), []);

  useEffect(() => {
    let live = true;
    api<{ items: Escalated[] }>("/admin/v1/refunds/escalated").then(
      (answer) => { if (live) { setItems(answer.items); setFailed(false); } },
      () => { if (live) setFailed(true); },
    );
    return () => { live = false; };
  }, [api, round]);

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

  return (
    <main className="admin">
      <h1>Stuck refunds</h1>
      {message && <p role="status">{message}</p>}
      {failed && <Failed what="The list" onRetry={() => setRound(round + 1)} />}
      {!failed && !items && (
        <div className="admin-waiting" role="status" aria-label="Loading the list">
          <span className="skel" /><span className="skel" /><span className="skel" />
        </div>
      )}
      {!failed && items?.length === 0 && <Notice title="No refund needs a person" />}
      {!failed && !!items?.length && (
        <table>
          <thead><tr><th>Since</th><th>Booking</th><th>Amount</th><th>Why</th><th>Retry</th></tr></thead>
          <tbody>
            {items.map((item) => (
              <tr key={item.refundId}>
                <td className="num">{item.escalatedAt && when(item.escalatedAt)}</td>
                <td><Link to={`/bookings/${item.bookingId}`} viewTransition>{item.bookingId.slice(0, 8)}</Link></td>
                <td className="num">{formatPaise(item.amountPaise)}</td>
                <td>{item.reason}</td>
                <td>
                  {chosen?.refundId === item.refundId ? (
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
    </main>
  );
}
