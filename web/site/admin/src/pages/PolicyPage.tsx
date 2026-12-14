import { useEffect, useState } from "react";
import { Failed } from "../../../src/components/State";
import { dropDraft, takeDraft, useAuth } from "../auth";
import { type Row, type Slab, toRows, toSlabs } from "../lib/policy";
import { words } from "../lib/words";
import { useApi } from "../useApi";

interface Policy { version: number; slabs: Slab[] }
interface Draft { rows: Row[]; key: string }
const DRAFT = "seatflow.admin.policy";

export function PolicyPage() {
  const api = useApi();
  const { confirmed } = useAuth();
  const [policy, setPolicy] = useState<Policy | null>(null);
  const [failed, setFailed] = useState(false);
  const [round, setRound] = useState(0);
  const [draft, setDraft] = useState<Draft | null>(() => takeDraft<Draft>(DRAFT));
  const [message, setMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  useEffect(() => dropDraft(DRAFT), []);

  useEffect(() => {
    let live = true;
    api<Policy>("/admin/v1/refund-policies/active").then(
      (answer) => { if (live) { setPolicy(answer); setFailed(false); } },
      () => { if (live) setFailed(true); },
    );
    return () => { live = false; };
  }, [api, round]);

  if (failed) return <main className="admin"><Failed what="The policy" onRetry={() => setRound(round + 1)} /></main>;
  if (!policy) {
    return (
      <main className="admin">
        <h1>Refund rules</h1>
        <div className="admin-waiting" role="status" aria-label="Loading the policy">
          <span className="skel" /><span className="skel" /><span className="skel" />
        </div>
      </main>
    );
  }

  const rows = draft?.rows ?? toRows(policy.slabs);
  // a changed form is a new request, so it gets a new key
  const change = (next: Row[]) => setDraft({ rows: next, key: crypto.randomUUID() });
  const edit = (i: number, more: Partial<Row>) => change(rows.map((r, at) => (at === i ? { ...r, ...more } : r)));
  const slabs = toSlabs(rows);

  async function publish() {
    if (!draft || !slabs) return;
    setMessage(null);
    if (!(await confirmed("/policy", DRAFT, draft))) return;
    setBusy(true);
    try {
      await api("/admin/v1/refund-policies", { method: "POST", body: { slabs }, idempotencyKey: draft.key });
      setDraft(null);
      setMessage("Published. Bookings already made keep the rules they were sold with.");
      setRound((n) => n + 1);
    } catch (error) {
      setMessage(words(error));
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="admin">
      <h1>Refund rules</h1>
      <p className="admin-note">Version <span className="num">{policy.version}</span> is in force. Under the last row nothing is refunded.</p>
      {message && <p role="status">{message}</p>}
      <div className="admin-panel">
        <table>
          <thead><tr><th>Hours before the show</th><th>Exactly at that hour counts</th><th>Refund percent</th><th /></tr></thead>
          <tbody>
            {rows.map((row, i) => (
              <tr key={i}>
                <td><input inputMode="decimal" aria-label="Hours" value={row.hours} onChange={(e) => edit(i, { hours: e.target.value })} /></td>
                <td><input type="checkbox" aria-label="Exactly at that hour counts" checked={row.inclusive} onChange={(e) => edit(i, { inclusive: e.target.checked })} /></td>
                <td><input inputMode="numeric" aria-label="Refund percent" value={row.percent} onChange={(e) => edit(i, { percent: e.target.value })} /></td>
                <td><button type="button" className="button quiet small" onClick={() => change(rows.filter((_, at) => at !== i))}>Remove</button></td>
              </tr>
            ))}
          </tbody>
        </table>
        <p><button type="button" className="button quiet small" onClick={() => change([...rows, { hours: "", inclusive: true, percent: "" }])}>Add a row</button></p>
      </div>
      {draft && !slabs && <p className="admin-problem" role="alert">Each row must start later than the row under it and refund no less.</p>}
      <p><button type="button" className="button" disabled={!draft || !slabs || busy} onClick={() => void publish()}>Publish new rules</button></p>
    </main>
  );
}
