import type { FeedMessage, Snapshot } from "../api/seats";
import type { SeatState } from "../api/types";

export interface LiveMap {
  showVersion: number; feedVersion: number; seats: Map<string, { state: SeatState; expiresAt?: string }>;
}

export const fromSnapshot = (s: Snapshot): LiveMap => ({
  showVersion: s.showVersion, feedVersion: s.feedVersion,
  seats: new Map(s.seats.map((seat) => [seat.seatId, { state: seat.state, expiresAt: seat.expiresAt }])),
});

/** RFC 0001 section 9: anything but the next version means the map may be wrong. */
export function apply(map: LiveMap, m: FeedMessage, draining = false): { map: LiveMap; resync: boolean } {
  if (draining && !m.resync && m.feedVersion <= map.feedVersion) return { map, resync: false };
  if (m.resync || m.feedVersion !== map.feedVersion + 1 || !m.seatId || !m.state) return { map, resync: true };
  const seats = new Map(map.seats).set(m.seatId, { state: m.state, expiresAt: m.expiresAt });
  return { map: { ...map, feedVersion: m.feedVersion, seats }, resync: false };
}

/** Frees the held seats whose time has passed. The same map back when there are none. */
export function expire(map: LiveMap, now: number): LiveMap {
  const over = [...map.seats].filter(([, s]) => s.state === "HELD" && s.expiresAt && Date.parse(s.expiresAt) <= now);
  if (over.length === 0) return map;
  const seats = new Map(map.seats);
  for (const [seatId] of over) seats.set(seatId, { state: "AVAILABLE" });
  return { ...map, seats };
}
