/* One booking's cancel: ask what it returns, then cancel for exactly that. No React, and no sum of its own. */
import type { Booking, Quote } from "../api/bookings";
import { ApiError } from "../api/http";

export type CancelView =
  | { step: "closed"; note: string }
  | { step: "asking" }
  | { step: "quoted"; quote: Quote; busy: boolean; note: string }
  | { step: "failed"; text: string };

interface Deps {
  quote(): Promise<Quote>;
  cancel(expectedRefundPaise: number): Promise<Booking>;
  done(booking: Booking): void;
  /** The booking may no longer be what the page shows. */
  stale(): void;
  signIn(): void;
  emit(view: CancelView): void;
}

const CHANGED = "The refund changed while you were deciding. Check it again.";
const GONE = "This booking can no longer be cancelled.";
const SHOW_OFF = "This show was cancelled. You do not need to cancel: the full amount comes back.";
const SILENT = "No answer yet. Confirm again. It will not cancel twice.";

const failureOf = (cause: unknown) => (cause instanceof ApiError ? cause : new ApiError(-1, "BUG", {}));

export function cancelFlow(deps: Deps) {
  let view: CancelView = { step: "closed", note: "" };
  /** Closing the panel makes what is still on its way irrelevant. */
  let turn = 0;

  const show = (next: CancelView) => deps.emit((view = next));
  const close = (note = "") => {
    turn++;
    show({ step: "closed", note });
  };

  /** True when the refusal is dealt with here, whatever was being asked. */
  function refused(error: ApiError): boolean {
    if (error.status === 401) deps.signIn();
    else if (error.code === "NOT_CANCELLABLE" || error.code === "SHOW_CANCELLED") {
      deps.stale();
      close(error.code === "SHOW_CANCELLED" ? SHOW_OFF : GONE);
    } else return false;
    return true;
  }

  async function read(note: string) {
    const mine = ++turn;
    try {
      const quote = await deps.quote();
      if (mine === turn) show({ step: "quoted", quote, busy: false, note });
    } catch (cause) {
      if (mine !== turn || refused(failureOf(cause))) return;
      show({ step: "failed", text: "The refund could not be worked out. Try again in a moment." });
    }
  }

  return {
    close: () => close(),
    open() {
      show({ step: "asking" });
      return read("");
    },
    async confirm() {
      if (view.step !== "quoted" || view.busy || !view.quote.cancellable) return;
      const { quote } = view;
      const mine = ++turn;
      show({ step: "quoted", quote, busy: true, note: "" });
      try {
        const booking = await deps.cancel(quote.refundPaise);
        // the cancel happened whether or not the panel is still open
        deps.done(booking);
        if (mine === turn) close();
      } catch (cause) {
        const error = failureOf(cause);
        if (mine !== turn || refused(error)) return;
        if (error.code === "QUOTE_CHANGED") {
          show({ step: "asking" });
          return read(CHANGED);
        }
        const unsure = error.status === 0 || error.status === 429 || error.status >= 500;
        if (unsure) deps.stale();
        show({ step: "quoted", quote, busy: false, note: unsure ? SILENT : "That did not work. Try again in a moment." });
      }
    },
  };
}
