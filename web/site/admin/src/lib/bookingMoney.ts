/* One booking's money as Payment's admin API answers it (services/payment, BookingMoney). */
export type Result = "MATCH" | "MISMATCH" | "PENDING" | "UNKNOWN";
export type State = "FOUND" | "NONE" | "UNAVAILABLE";

export interface OurPayment {
  paymentId: string; status: string; amountPaise: number; postedPaise: number | null; refundedPaise: number;
  providerPaymentId: string | null; ledgerTransactionId: string | null; failureCode: string | null; escalationReason: string | null;
}
export interface OurRefund {
  refundId: string; status: string; amountPaise: number; feePaise: number; slabPercent: number | null; trigger: string;
  ledgerTransactionId: string | null; escalationReason: string | null;
}
export interface TheirRecord {
  paymentId: string; refundId?: string; status: string; amountMinor: number; refundedMinor?: number;
  ledgerTransactionId: string | null; failureCode: string | null; attention: boolean;
}
export interface Entry { ledgerTransactionId: string; type: string; amountMinor: number; currency: string; createdAt: string }
export interface Check { subject: "CHARGE" | "REFUND" | "CHARGE_ENTRY" | "REFUND_ENTRY"; result: Result; seatflowPaise: number | null; providerPaise: number | null }
export interface BookingMoney {
  bookingId: string;
  seatflow: { payment: OurPayment | null; refund: OurRefund | null };
  provider: {
    payment: { state: State; record: TheirRecord | null };
    refund: { state: State; record: TheirRecord | null };
    entries: { state: "COMPLETE" | "PARTIAL" | "UNAVAILABLE"; items: Entry[] };
  };
  checks: Check[];
}

export const SUBJECTS: Record<Check["subject"], string> = {
  CHARGE: "Charge", REFUND: "Refund", CHARGE_ENTRY: "Charge in the Ledger's books", REFUND_ENTRY: "Refund in the Ledger's books",
};
export const RESULTS: Record<Result, string> = { MATCH: "Match", MISMATCH: "Do not match", PENDING: "Not settled yet", UNKNOWN: "Not compared" };

/** The one sentence at the top. A mismatch wins over anything unread, and unread over unfinished. */
export function verdict(money: BookingMoney): { title: string; tone: "good" | "bad" | "open" } {
  const has = (result: Result) => money.checks.some((c) => c.result === result);
  const { payment, refund, entries } = money.provider;
  if (has("MISMATCH")) return { title: "The two records do not match", tone: "bad" };
  if (payment.state === "UNAVAILABLE" || refund.state === "UNAVAILABLE" || entries.state === "UNAVAILABLE") {
    return { title: "Provider unavailable", tone: "open" };
  }
  if (entries.state === "PARTIAL") return { title: "Not all Ledger entries were read", tone: "open" };
  if (has("UNKNOWN")) return { title: "Provider unavailable", tone: "open" };
  if (has("PENDING")) return { title: "Not settled yet", tone: "open" };
  if (money.checks.length === 0) return { title: "No money records on either side", tone: "open" };
  return { title: "The two records match", tone: "good" };
}
