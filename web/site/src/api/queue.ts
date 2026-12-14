/* The waiting room, through the gateway (services/waiting-room: api). */
import { request } from "./http";

export interface QueueStatus {
  admitted: boolean; position?: number; queueSize?: number; estimatedWaitSeconds?: number;
  admissionToken?: string; expiresAt?: string;
}

const queue = (showId: string) => `/v1/shows/${encodeURIComponent(showId)}/queue`;

export const joinQueue = (showId: string, token: string) =>
  request<QueueStatus>(queue(showId), { method: "POST", token });
/** Also the heartbeat: without it the place in line lapses after 15 seconds. */
export const queueStatus = (showId: string, token: string) =>
  request<QueueStatus>(`${queue(showId)}/me`, { token });
export const leaveQueue = (showId: string, token: string) =>
  request<void>(`${queue(showId)}/me`, { method: "DELETE", token });
