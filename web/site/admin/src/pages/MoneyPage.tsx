import { useEffect, useState } from "react";
import { Link, useParams } from "react-router";
import { Notice } from "../../../src/components/State";
import { formatPaise } from "../../../src/lib/money";
import { when } from "../lib/audit";
import { type BookingMoney, RESULTS, SUBJECTS, verdict } from "../lib/bookingMoney";
import { words } from "../lib/words";
import { useApi } from "../useApi";

const paise = (value: number | null | undefined) => (value === null || value === undefined ? "Not there" : formatPaise(value));

/** Rows of label and value; an empty value is left out. */
function Facts({ rows }: { rows: [string, string | null | undefined][] }) {
  return (
    <dl className="admin-facts">
      {rows.filter(([, value]) => value).map(([name, value]) => (
        <div key={name}><dt>{name}</dt><dd className="num">{value}</dd></div>
      ))}
    </dl>
  );
}

function Ours({ money }: { money: BookingMoney }) {
  const { payment, refund } = money.seatflow;
  return (
    <section className="admin-panel">
      <h2>SeatFlow</h2>
      <p className="admin-note">What our Payment service recorded.</p>
      <h3>Payment</h3>
      {payment ? (
        <Facts rows={[
          ["State", payment.status], ["Amount", formatPaise(payment.amountPaise)],
          ["Refunded", formatPaise(payment.refundedPaise)], ["Failure", payment.failureCode],
          ["Needs a person", payment.escalationReason], ["Ledger entry", payment.ledgerTransactionId],
        ]} />
      ) : <p>SeatFlow has no payment for this booking.</p>}
      <h3>Refund</h3>
      {refund ? (
        <Facts rows={[
          ["State", refund.status], ["Amount", formatPaise(refund.amountPaise)], ["Fee kept", formatPaise(refund.feePaise)],
          ["Asked for by", refund.trigger], ["Needs a person", refund.escalationReason],
          ["Ledger entry", refund.ledgerTransactionId],
        ]} />
      ) : <p>SeatFlow has no refund for this booking.</p>}
    </section>
  );
}

function Their({ side, what }: { side: BookingMoney["provider"]["payment"]; what: "payment" | "refund" }) {
  if (side.state === "UNAVAILABLE") return <p className="admin-problem">Provider unavailable.</p>;
  if (!side.record) return <p>The Ledger has no {what} for this booking.</p>;
  const r = side.record;
  return (
    <Facts rows={[
      ["State", r.status], ["Amount", formatPaise(r.amountMinor)],
      ["Refunded", r.refundedMinor === undefined ? null : formatPaise(r.refundedMinor)],
      ["Failure", r.failureCode], ["Needs a person", r.attention ? "Yes" : null], ["Ledger entry", r.ledgerTransactionId],
    ]} />
  );
}

function Money({ bookingId }: { bookingId: string }) {
  const api = useApi();
  const [money, setMoney] = useState<BookingMoney | null>(null);
  const [problem, setProblem] = useState<string | null>(null);
  const [round, setRound] = useState(0);

  useEffect(() => {
    let live = true;
    api<BookingMoney>(`/admin/v1/payments/by-booking/${encodeURIComponent(bookingId)}`).then(
      (answer) => { if (live) setMoney(answer); },
      (error) => { if (live) setProblem(words(error)); },
    );
    return () => { live = false; };
  }, [api, bookingId, round]);

  const again = () => { setProblem(null); setMoney(null); setRound(round + 1); };

  if (problem) {
    return (
      <Notice title="The records did not load" action={<button type="button" className="button" onClick={again}>Try again</button>}>
        {problem}
      </Notice>
    );
  }
  if (!money) {
    return (
      <div className="admin-waiting" role="status" aria-label="Loading the records">
        <span className="skel" /><span className="skel" /><span className="skel" />
      </div>
    );
  }
  const { title, tone } = verdict(money);
  const { payment, refund, entries } = money.provider;
  return (
    <>
      <div className={`admin-verdict ${tone}`} role="status">
        <strong>{title}</strong>
        <button type="button" className="button quiet small" onClick={again}>Read again</button>
      </div>
      <div className="admin-sides">
        <Ours money={money} />
        <section className="admin-panel">
          <h2>Ledger</h2>
          <p className="admin-note">The payment provider's own records, read through its API.</p>
          <h3>Payment</h3>
          <Their side={payment} what="payment" />
          <h3>Refund</h3>
          <Their side={refund} what="refund" />
        </section>
      </div>

      {money.checks.length > 0 && (
        <>
          <h2>Do they agree</h2>
          <table>
            <thead><tr><th>What</th><th>SeatFlow</th><th>Ledger</th><th>Result</th></tr></thead>
            <tbody>
              {money.checks.map((check) => (
                <tr key={check.subject} className={check.result === "MISMATCH" ? "admin-gap" : undefined}>
                  <td>{SUBJECTS[check.subject]}</td>
                  <td className="num">{paise(check.seatflowPaise)}</td>
                  <td className="num">{check.result === "UNKNOWN" ? "Not read" : paise(check.providerPaise)}</td>
                  <td>{RESULTS[check.result]}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}

      <h2>The Ledger's money entries</h2>
      <p className="admin-note">
        The Ledger's reports give one amount for each entry. The debit and credit lines on each account are not part of its
        API, so they are not shown. An entry appears a few seconds after it is made.
      </p>
      {entries.state === "UNAVAILABLE" && <p className="admin-problem">Provider unavailable.</p>}
      {entries.state === "PARTIAL" && <p className="admin-problem">The report was too long to read to the end. Entries may be missing.</p>}
      {entries.state === "COMPLETE" && entries.items.length === 0 && <p>No entry names this booking.</p>}
      {entries.items.length > 0 && (
        <table>
          <thead><tr><th>When</th><th>Kind</th><th>Amount</th><th>Entry</th></tr></thead>
          <tbody>
            {entries.items.map((entry) => (
              <tr key={entry.ledgerTransactionId}>
                <td className="num">{when(entry.createdAt)}</td>
                <td>{entry.type}</td>
                <td className="num">{formatPaise(entry.amountMinor)}</td>
                <td className="num">{entry.ledgerTransactionId}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  );
}

export function MoneyPage() {
  const { bookingId = "" } = useParams();
  return (
    <main className="admin">
      <Link to={`/bookings/${bookingId}`} viewTransition className="back">Back to the trace</Link>
      <h1>Payment and Ledger</h1>
      <p className="admin-note num">{bookingId}</p>
      {/* keyed, so one booking never shows another's records */}
      <Money key={bookingId} bookingId={bookingId} />
    </main>
  );
}
