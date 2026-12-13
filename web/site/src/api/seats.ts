/* Seat's hold API and live feed, through the gateway (services/seat: hold, feed). */
import { API, request } from "./http";
import type { SeatState } from "./types";

export interface Snapshot {
  showVersion: number; feedVersion: number; seats: { seatId: string; state: SeatState; expiresAt?: string }[];
}
export interface FeedMessage {
  feedVersion: number; seatId?: string; state?: SeatState; expiresAt?: string; resync?: boolean;
}
export interface Hold {
  holdId: string; expiresAt: string; seatIds: string[]; fencing: { generation: number; counter: number };
}

const show = (showId: string) => `/v1/shows/${encodeURIComponent(showId)}`;
const one = (showId: string, holdId: string) => `${show(showId)}/holds/${encodeURIComponent(holdId)}`;

export const snapshot = (showId: string, token: string) => request<Snapshot>(`${show(showId)}/seats`, { token });

export const holdSeats = (
  showId: string, body: { seatIds: string[]; showVersion: number },
  o: { token: string; key: string; admission?: string },
) => request<Hold>(`${show(showId)}/holds`, {
  method: "POST", body, token: o.token, idempotencyKey: o.key,
  headers: o.admission ? { "X-Admission-Token": o.admission } : undefined,
});

export const renewHold = (showId: string, holdId: string, token: string) =>
  request<{ holdId: string; expiresAt: string }>(`${one(showId, holdId)}/renew`, { method: "POST", token });

export const releaseHold = (showId: string, holdId: string, token: string) =>
  request<void>(one(showId, holdId), { method: "DELETE", token });

/** A browser cannot set Authorization on a WebSocket, so the token travels as a subprotocol. */
export const feedSocket = (showId: string, token: string) =>
  new WebSocket(`${API.replace(/^http/, "ws")}${show(showId)}/feed`, ["seatflow.feed.v1", `bearer.${token}`]);
