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
/** What can be searched: the tabs, and a customer named by one of their bookings so no user id is ever handled. */
export type Query = Filter | "customerOfBooking";
export type List = "booking" | "show" | "customer" | "request";
export const LISTS: Record<Filter, List> = { bookingId: "booking", showId: "show", userId: "customer", correlationId: "request" };

/** One row of a recent list, as Audit answers it. `customer` is already masked. */
export interface Activity { bookingId?: string; showId?: string; customer?: string; correlationId?: string; type: string; occurredAt: string }

export const recentPath = (by: List) => `/admin/v1/audit/recent?by=${by}`;

export const HINTS: Record<Filter, string> = {
  bookingId: "Pick a booking below, or paste a booking id. It is at the end of the booking page's address and on the Refunds screen.",
  showId: "Type a movie name, or pick a show below. A show id is at the end of the show page's address.",
  userId: "Pick a customer below, or paste a full customer id from Keycloak's list of users.",
  correlationId: "Pick a request below, or paste a request id: correlationId in a service's log line, or the X-Correlation-Id response header.",
};

export const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** What to say instead of searching for something that cannot be that kind of id. */
export function pasteProblem(filter: Filter, value: string): string | null {
  // a request id is whatever the caller sent, so only its characters are checked
  return (filter === "correlationId" ? ID : UUID).test(value) ? null : `That is not ${NAMES[filter]}. ${HINTS[filter]}`;
}
const NAMES: Record<Filter, string> = { bookingId: "a booking id", showId: "a show id", userId: "a customer id", correlationId: "a request id" };

export interface ShowName { movieTitle: string; venueName: string; screenName: string; startsAt: string }
const showTime = new Intl.DateTimeFormat("en-IN", { timeZone: "Asia/Kolkata", weekday: "short", day: "numeric", month: "short", hour: "numeric", minute: "2-digit" });
export const showLabel = (s: ShowName) => `${s.movieTitle}, ${s.venueName} ${s.screenName}, ${showTime.format(new Date(s.startsAt))}`;

/** What Audit accepts as a filter value. */
export const ID = /^[A-Za-z0-9._-]{1,128}$/;

export function searchPath(filter: Query, value: string, afterId?: number): string {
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
