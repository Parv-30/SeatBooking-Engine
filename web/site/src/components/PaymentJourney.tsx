/* The two systems as two lanes, the payment stepping between them. What each step says is decided in lib/journey. */
import type { Step, StepState } from "../lib/journey";
import "./PaymentJourney.css";

/** The state in words, so it never rests on colour or shape alone. */
const WORDS: Record<StepState, string> = {
  done: "Done", active: "Now", todo: "Not yet", unsure: "Not known", stopped: "Stopped", skipped: "Skipped",
};

export function PaymentJourney({ steps, compact = false }: { steps: Step[]; compact?: boolean }) {
  return (
    <section className="journey" aria-label="Who does what with your payment" data-compact={compact || undefined}>
      <header>
        <h2>Two systems, one payment</h2>
        <p>Ledger is a separate payment provider, standing in for the card company and the bank. A ticket needs its signed or authenticated confirmation. Test money only.</p>
      </header>
      <div className="journey-lanes" style={{ gridTemplateColumns: `132px repeat(${steps.length}, minmax(0, 1fr))` }}>
        <p className="journey-lane seatflow" aria-hidden="true"><b>SeatFlow</b>books seats</p>
        <p className="journey-lane ledger" aria-hidden="true"><b>Ledger</b>moves money</p>
        <ol>
          {steps.map((step, i) => (
            <li key={step.id} data-by={step.by} data-state={step.state} data-step={step.id}
              aria-current={step.state === "active" ? "step" : undefined} style={{ gridColumn: i + 2 }}>
              {/* keyed by state: a step that changes pops once */}
              <span key={step.state} className="journey-mark num" aria-hidden="true">{i + 1}</span>
              <div>
                <h3><span className="sr-only">{step.by === "ledger" ? "Ledger: " : "SeatFlow: "}</span>{step.title}</h3>
                <p className="journey-text">{step.text}</p>
                <p className="journey-state">{WORDS[step.state]}</p>
              </div>
            </li>
          ))}
        </ol>
      </div>
    </section>
  );
}
