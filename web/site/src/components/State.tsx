import type { ReactNode } from "react";
import "./State.css";

interface Props { title: string; children?: ReactNode; action?: ReactNode }

/** Nothing to show, something went wrong, or the page is not there: one heading and one way on. */
export function Notice({ title, children, action }: Props) {
  return (
    <div className="notice">
      <span className="notice-shapes" aria-hidden="true"><i /><i /><i /></span>
      <h2>{title}</h2>
      {children && <p>{children}</p>}
      {action}
    </div>
  );
}

export function Failed({ what, onRetry }: { what: string; onRetry(): void }) {
  return (
    <Notice title={`${what} did not load`}
      action={<button type="button" className="button" onClick={onRetry}>Try again</button>}>
      The box office did not answer properly. Try again in a moment.
    </Notice>
  );
}
