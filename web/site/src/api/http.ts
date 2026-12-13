export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string, readonly body: Record<string, unknown>) {
    super(code);
  }
}
export interface RequestOptions {
  method?: "GET" | "POST" | "DELETE"; body?: unknown; token?: string | null; idempotencyKey?: string;
  headers?: Record<string, string>;
}
export const API = import.meta.env.VITE_API_URL ?? "http://localhost:8088";

/** One call to the gateway. Every failure is an ApiError; status 0 means nothing answered. */
export async function request<T>(path: string, o: RequestOptions = {}): Promise<T> {
  const headers: Record<string, string> = { ...o.headers };
  if (o.token) headers.Authorization = `Bearer ${o.token}`;
  if (o.idempotencyKey) headers["Idempotency-Key"] = o.idempotencyKey;
  if (o.body !== undefined) headers["Content-Type"] = "application/json";
  let res: Response;
  let text: string;
  try {
    res = await fetch(API + path, {
      method: o.method ?? "GET", headers,
      body: o.body === undefined ? undefined : JSON.stringify(o.body),
      signal: AbortSignal.timeout(15_000),
    });
    text = await res.text();
  } catch {
    throw new ApiError(0, "UNREACHABLE", {});
  }
  let data;
  try {
    data = text ? JSON.parse(text) : undefined;
  } catch {
    throw new ApiError(res.status, "UNAVAILABLE", {});
  }
  if (!res.ok) {
    throw new ApiError(res.status, data?.code ?? (res.status === 429 ? "TOO_MANY_REQUESTS" : "UNAVAILABLE"), data ?? {});
  }
  return data as T;
}
