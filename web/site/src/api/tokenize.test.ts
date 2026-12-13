import { afterEach, expect, test, vi } from "vitest";
import { tokenize } from "./tokenize";

afterEach(() => vi.unstubAllGlobals());

const card = { number: "4111111111111111", expiryMonth: 12, expiryYear: 2030, cvc: "123" };

test("card details go only to the simulator, in the body", async () => {
  const fetch = vi.fn(async () => new Response('{"token":"tok_abcdef0123"}', { status: 201 }));
  vi.stubGlobal("fetch", fetch);
  await expect(tokenize(card)).resolves.toBe("tok_abcdef0123");
  expect(fetch).toHaveBeenCalledTimes(1);
  const [url, init] = fetch.mock.calls[0] as unknown as [string, RequestInit];
  expect(url).toBe("http://127.0.0.1:8095/v1/card-tokens");
  expect(init.method).toBe("POST");
  expect(JSON.parse(init.body as string)).toEqual(card);
  expect(init).toMatchObject({ credentials: "omit", referrerPolicy: "no-referrer", cache: "no-store" });
});

test("a refusal keeps its code and carries nothing of the card", async () => {
  vi.stubGlobal("fetch", vi.fn(async () => new Response('{"code":"INVALID_CARD","message":"x"}', { status: 422 })));
  const error = await tokenize(card).catch((e: unknown) => e);
  expect(error).toMatchObject({ status: 422, code: "INVALID_CARD", body: {} });
  expect(JSON.stringify(error)).not.toContain(card.number);
});

test("no answer, or an answer without a token, is an ApiError", async () => {
  vi.stubGlobal("fetch", vi.fn(async () => { throw new TypeError(`failed for ${card.number}`); }));
  const error = await tokenize(card).catch((e: unknown) => e);
  expect(error).toMatchObject({ status: 0, code: "UNREACHABLE" });
  expect(String((error as Error).message + (error as Error).cause)).not.toContain(card.number);
  vi.stubGlobal("fetch", vi.fn(async () => new Response("<html>", { status: 201 })));
  await expect(tokenize(card)).rejects.toMatchObject({ status: 201, code: "UNAVAILABLE" });
});
