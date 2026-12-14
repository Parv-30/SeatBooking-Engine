/* One row as Audit's admin API answers it (services/audit/internal/api). */
export interface AuditItem {
  id: number; producer: string; aggregateId: string; kind: string; aggregateSeq: number; aggregateSeqTo: number;
  type: string; occurredAt: string; actor?: { id: string; role: string }; correlationId?: string;
  payload?: Record<string, unknown>; links?: { trace: string; logs: string };
}

export const FILTERS = [
  { value: "bookingId", label: "Booking" }, { value: "showId", label: "Show" },
  { value: "userId", label: "Customer" }, { value: "correlationId", label: "Request" },
] as const;
export type Filter = (typeof FILTERS)[number]["value"];

/** What Audit accepts as a filter value. */
export const ID = /^[A-Za-z0-9._-]{1,128}$/;

export function searchPath(filter: Filter, value: string, afterId?: number): string {
  const query = new URLSearchParams({ [filter]: value });
  if (afterId) query.set("afterId", String(afterId));
  return `/admin/v1/audit/events?${query}`;
}

export function bookingOf(item: AuditItem): string | null {
  const id = item.payload?.bookingId;
  if (typeof id === "string") return id;
  return item.producer === "booking-service" ? item.aggregateId : null;
}

const clock = new Intl.DateTimeFormat("en-IN", { timeZone: "Asia/Kolkata", day: "numeric", month: "short", hour: "2-digit", minute: "2-digit", second: "2-digit" });
export const when = (iso: string) => clock.format(new Date(iso));
