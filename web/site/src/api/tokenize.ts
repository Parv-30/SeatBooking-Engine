/*
 * The one place card details leave the page: straight to the Ledger's card simulator, never to a SeatFlow service
 * (project-rules.md invariant 11). Errors carry a status and a code and nothing that was sent.
 */
import { ApiError } from "./http";

const TOKENIZE_URL = import.meta.env.VITE_TOKENIZE_URL ?? "http://127.0.0.1:8095";

export interface Card { number: string; expiryMonth: number; expiryYear: number; cvc: string }

export async function tokenize(card: Card): Promise<string> {
  let res: Response;
  try {
    res = await fetch(`${TOKENIZE_URL}/v1/card-tokens`, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${import.meta.env.VITE_LEDGER_PUBLISHABLE_KEY ?? ""}`, "Content-Type": "application/json",
      },
      body: JSON.stringify(card),
      credentials: "omit", referrerPolicy: "no-referrer", cache: "no-store",
      signal: AbortSignal.timeout(10_000),
    });
  } catch {
    throw new ApiError(0, "UNREACHABLE", {});
  }
  const data: { token?: unknown; code?: unknown } = await res.json().catch(() => ({}));
  if (!res.ok || typeof data.token !== "string") {
    throw new ApiError(res.status, typeof data.code === "string" ? data.code : "UNAVAILABLE", {});
  }
  return data.token;
}
