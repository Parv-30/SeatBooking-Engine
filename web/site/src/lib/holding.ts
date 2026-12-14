/* What a hold leaves behind, and what Seat's refusals mean. */
import type { ApiError } from "../api/http";
import type { Hold } from "../api/seats";

/** `owner` keeps one account's hold from showing to the next one in the same tab. */
export type StoredHold = Hold & {
  owner: string; extended?: boolean;
  /** The version the hold was made against: the booking is asked for with the same one every time. */
  showVersion?: number;
  /** Booking was asked for and has not answered for certain. */
  asked?: boolean;
  /** While `asked`, `expiresAt` is stretched and this is the hold's own. */
  heldUntil?: string;
  /** The booking these seats went to. */
  bookingId?: string;
};
export interface Admission { admissionToken: string; expiresAt: string; owner: string }

const holdKey = (showId: string) => `seatflow.hold.${showId}`;
const admissionKey = (showId: string) => `seatflow.admission.${showId}`;

function read<T>(key: string, store: Storage): T | null {
  try {
    return JSON.parse(store.getItem(key) ?? "null") as T | null;
  } catch {
    store.removeItem(key);
    return null;
  }
}

export const saveHold = (showId: string, hold: StoredHold, store: Storage = sessionStorage) =>
  store.setItem(holdKey(showId), JSON.stringify(hold));
export const clearHold = (showId: string, store: Storage = sessionStorage) => store.removeItem(holdKey(showId));

export function loadHold(showId: string, owner: string, now = Date.now(), store: Storage = sessionStorage) {
  const hold = read<StoredHold>(holdKey(showId), store);
  if (hold && (hold.owner !== owner || !(Date.parse(hold.expiresAt) > now))) {
    clearHold(showId, store);
    return null;
  }
  return hold;
}

/** Booking's reservation window. An asked or booked hold is remembered this long, not only for the hold's own time. */
const RESERVED_MS = 10 * 60_000;

/** Saved before Booking is asked: the answer may never come, and the same hold has to ask again. */
export const askingHold = (hold: StoredHold, now = Date.now()): StoredHold => ({
  ...hold, asked: true, heldUntil: hold.heldUntil ?? hold.expiresAt, expiresAt: new Date(now + RESERVED_MS).toISOString(),
});

export function unaskedHold({ heldUntil, ...hold }: StoredHold): StoredHold {
  return { ...hold, asked: false, expiresAt: heldUntil ?? hold.expiresAt };
}

export function bookedHold({ heldUntil, ...hold }: StoredHold, bookingId: string, reservedUntil: string | null): StoredHold {
  void heldUntil;
  return { ...hold, asked: false, bookingId, expiresAt: reservedUntil ?? hold.expiresAt };
}

/** A booking that is over lets the seat page start again. */
export function clearBooked(showId: string, bookingId: string, store: Storage = sessionStorage) {
  if (read<StoredHold>(holdKey(showId), store)?.bookingId === bookingId) clearHold(showId, store);
}

export const saveAdmission = (showId: string, a: Admission, now = Date.now(), store: Storage = sessionStorage) =>
  store.setItem(admissionKey(showId), JSON.stringify({ ...a, savedAt: now }));
export const clearAdmission = (showId: string, store: Storage = sessionStorage) =>
  store.removeItem(admissionKey(showId));

/** Seat decides whether a token is still good. The minute's grace stops a fast clock sending you back to the line. */
export function loadAdmission(showId: string, owner: string, now = Date.now(), store: Storage = sessionStorage) {
  const a = read<Admission & { savedAt: number }>(admissionKey(showId), store);
  if (!a || a.owner !== owner) return null;
  return Date.parse(a.expiresAt) > now || now - a.savedAt < 60_000 ? a.admissionToken : null;
}

export interface Attempt { selection: string; key: string }

/** The same seats of the same show version keep their Idempotency-Key, so a retry finds the hold it made. */
export function attemptFor(
  previous: Attempt | null, seatIds: readonly string[], showVersion: number,
  newKey: () => string = () => crypto.randomUUID(),
): Attempt {
  const selection = `${showVersion}:${[...seatIds].sort().join()}`;
  return previous?.selection === selection ? previous : { selection, key: newKey() };
}

export interface HoldFailure {
  text: string;
  then: "taken" | "queue" | "refetch" | "closed" | "stay";
  seats: string[];
  /** False when the hold may exist all the same, so the key has to be kept. */
  settled: boolean;
}

const BUSY = "The box office is busy. Try again in a moment.";

export function holdFailure({ status, code, body }: ApiError): HoldFailure {
  const seats = Array.isArray(body.seatIds) ? body.seatIds.filter((s) => typeof s === "string") : [];
  const settled = status !== 0 && status < 500 && code !== "IDEMPOTENCY_IN_PROGRESS";
  const answer = (then: HoldFailure["then"], text: string): HoldFailure => ({ then, text, seats, settled });
  switch (code) {
    case "SEAT_ALREADY_HELD": return answer("taken", takenText(seats));
    case "ACTIVE_HOLD_EXISTS": return answer("stay", "You already hold seats for this show. They free up within 5 minutes.");
    case "ADMISSION_REQUIRED":
    case "ADMISSION_INVALID": return answer("queue", "");
    case "SHOW_VERSION_MISMATCH": return answer("refetch", "This show changed. Check your seats.");
    case "SHOW_NOT_BOOKABLE": return answer("closed", "Booking for this show has closed.");
  }
  if (status === 429 || status === 503 || status === 0 || code === "IDEMPOTENCY_IN_PROGRESS") return answer("stay", BUSY);
  return answer("stay", "That did not work. Try again in a moment.");
}

export function takenText(seats: readonly string[]) {
  const names = seats.length > 1 ? `${seats.slice(0, -1).join(", ")} and ${seats.at(-1)}` : seats[0] ?? "that seat";
  return `Someone took ${names} first. Pick another seat.`;
}
