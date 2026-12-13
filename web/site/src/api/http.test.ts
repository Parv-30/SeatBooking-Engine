import { afterEach, expect, test, vi } from "vitest";
import { ApiError, request } from "./http";

afterEach(() => vi.unstubAllGlobals());
const answer = (status: number, body: string) =>
  vi.fn(async () => new Response(body || null, { status, headers: { "Content-Type": "application/json" } }));

test("sends token, key and JSON to the gateway", async () => {
  const fetch = answer(201, '{"holdId":"h"}');
  vi.stubGlobal("fetch", fetch);
  await expect(request("/v1/x", { method: "POST", token: "t", idempotencyKey: "k", body: { a: 1 } }))
    .resolves.toEqual({ holdId: "h" });
  const [url, init] = fetch.mock.calls[0] as unknown as [string, RequestInit];
  expect(url).toBe("http://localhost:8088/v1/x");
  expect(init.headers).toEqual({ Authorization: "Bearer t", "Idempotency-Key": "k", "Content-Type": "application/json" });
  expect(init.body).toBe('{"a":1}');
});

test("turns an error body into ApiError", async () => {
  vi.stubGlobal("fetch", answer(409, '{"code":"SEAT_ALREADY_HELD","seatIds":["C4"]}'));
  await expect(request("/v1/x")).rejects.toMatchObject({ status: 409, code: "SEAT_ALREADY_HELD", body: { seatIds: ["C4"] } });
});

test("copes with an empty 429 and an empty 204", async () => {
  vi.stubGlobal("fetch", answer(429, ""));
  await expect(request("/v1/x")).rejects.toEqual(new ApiError(429, "TOO_MANY_REQUESTS", {}));
  vi.stubGlobal("fetch", answer(204, ""));
  await expect(request("/v1/x")).resolves.toBeUndefined();
});

test("an error page that is not JSON is still an ApiError", async () => {
  vi.stubGlobal("fetch", answer(502, "<html>bad gateway</html>"));
  await expect(request("/v1/x")).rejects.toMatchObject({ status: 502, code: "UNAVAILABLE" });
  vi.stubGlobal("fetch", answer(200, "<html>not the API</html>"));
  await expect(request("/v1/x")).rejects.toMatchObject({ status: 200, code: "UNAVAILABLE" });
});

test("no answer at all is UNREACHABLE", async () => {
  vi.stubGlobal("fetch", vi.fn(async () => { throw new TypeError("fetch failed"); }));
  await expect(request("/v1/x")).rejects.toMatchObject({ status: 0, code: "UNREACHABLE" });
});
