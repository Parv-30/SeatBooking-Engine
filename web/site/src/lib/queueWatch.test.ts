import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { ApiError } from "../api/http";
import type { QueueStatus } from "../api/queue";
import { dotKeys, ordinal, type QueueView, waitText, watchQueue } from "./queueWatch";

beforeEach(() => { vi.useFakeTimers(); vi.setSystemTime(0); });
afterEach(() => { vi.useRealTimers(); });

const queued = (position: number): QueueStatus =>
  ({ admitted: false, position, queueSize: position + 10, estimatedWaitSeconds: 90 });
const admitted: QueueStatus = { admitted: true, admissionToken: "t", expiresAt: "2026-12-14T10:10:00Z" };
const refuse = (status: number, code: string, body = {}) => new ApiError(status, code, body);

function harness(joins: (QueueStatus | ApiError)[], polls: (QueueStatus | ApiError)[]) {
  const answer = (list: (QueueStatus | ApiError)[]) => vi.fn(async () => {
    const next = list.length > 1 ? list.shift()! : list[0];
    if (next instanceof ApiError) throw next;
    return next;
  });
  const join = answer(joins);
  const status = answer(polls);
  const views: QueueView[] = [];
  const watch = watchQueue({ join, status, emit: (v) => views.push(v) });
  return { watch, join, status, view: () => views[views.length - 1], tick: (ms = 0) => vi.advanceTimersByTimeAsync(ms) };
}

test("joins, asks every two seconds, and stops once admitted", async () => {
  const h = harness([queued(214)], [queued(200), admitted]);
  await h.tick();
  expect(h.view()).toMatchObject({ phase: "queued", position: 214, served: 0 });
  await h.tick(2000);
  expect(h.view()).toMatchObject({ phase: "queued", position: 200, served: 14 });
  await h.tick(2000);
  expect(h.view()).toEqual({ phase: "admitted", admissionToken: "t", expiresAt: "2026-12-14T10:10:00Z" });
  await h.tick(10_000);
  expect(h.status).toHaveBeenCalledTimes(2);
});

test("waits out the rejoin cooldown", async () => {
  const h = harness([refuse(409, "REJOIN_COOLDOWN", { retryAfterSeconds: 7 }), queued(3)], [queued(3)]);
  await h.tick();
  expect(h.view()).toEqual({ phase: "cooldown", until: 7000 });
  await h.tick(6999);
  expect(h.join).toHaveBeenCalledTimes(1);
  await h.tick(1);
  expect(h.view()).toMatchObject({ phase: "queued", position: 3 });
});

test("rejoins once when the place is lost, then says so", async () => {
  const h = harness([queued(5)], [refuse(404, "NOT_IN_QUEUE")]);
  await h.tick();
  await h.tick(2000);
  expect(h.join).toHaveBeenCalledTimes(2);
  await h.tick(2000);
  expect(h.view()).toEqual({ phase: "out" });
  await h.tick(10_000);
  expect(h.join).toHaveBeenCalledTimes(2);
  h.watch.rejoin();
  await h.tick();
  expect(h.join).toHaveBeenCalledTimes(3);
});

test.each([
  ["QUEUE_FULL", 503, {}, 5000],
  ["QUEUE_UNAVAILABLE", 503, { retryAfterSeconds: 2 }, 2000],
  ["TOO_MANY_REQUESTS", 429, {}, 5000],
  ["UNREACHABLE", 0, {}, 5000],
])("retries the join on %s", async (code, status, body, ms) => {
  const h = harness([refuse(status, code, body), queued(1)], [queued(1)]);
  await h.tick();
  expect(h.view().phase).toBe("retrying");
  await h.tick(ms - 1);
  expect(h.join).toHaveBeenCalledTimes(1);
  await h.tick(1);
  expect(h.view().phase).toBe("queued");
});

test("a failed heartbeat keeps the place on screen and asks again", async () => {
  const h = harness([queued(9)], [refuse(503, "QUEUE_UNAVAILABLE"), queued(8)]);
  await h.tick();
  await h.tick(2000);
  expect(h.view()).toMatchObject({ phase: "queued", position: 9, shaky: true });
  await h.tick(5000);
  expect(h.view()).toMatchObject({ phase: "queued", position: 8, shaky: false });
});

test("a refusal that will not change is final", async () => {
  const h = harness([refuse(400, "INVALID_SHOW_ID")], [queued(1)]);
  await h.tick(60_000);
  expect(h.view()).toEqual({ phase: "failed" });
  expect(h.join).toHaveBeenCalledTimes(1);
});

test("stop ends the asking", async () => {
  const h = harness([queued(9)], [queued(8)]);
  await h.tick();
  await h.watch.stop();
  await h.tick(10_000);
  expect(h.status).not.toHaveBeenCalled();
});

test("the dots ahead leave from the front, and new ones join next to you", () => {
  expect(dotKeys(4, 0)).toEqual([0, 1, 2]);
  expect(dotKeys(2, 2)).toEqual([2]);
  expect(dotKeys(214, 0)).toHaveLength(40);
  expect(dotKeys(209, 5)).toEqual(Array.from({ length: 40 }, (_, i) => i + 5));
  expect(dotKeys(1, 3)).toEqual([]);
});

test("words for the wait and the place", () => {
  expect([0, 30, 60, 61, 600].map(waitText)).toEqual([
    "Less than a minute", "Less than a minute", "About 1 minute", "About 2 minutes", "About 10 minutes",
  ]);
  expect([1, 2, 3, 4, 11, 12, 13, 21, 214].map(ordinal)).toEqual(
    ["1st", "2nd", "3rd", "4th", "11th", "12th", "13th", "21st", "214th"]);
});
