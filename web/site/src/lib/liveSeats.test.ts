import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { ApiError } from "../api/http";
import type { FeedMessage, Snapshot } from "../api/seats";
import { type FeedSocket, type LiveView, watchSeats } from "./liveSeats";

beforeEach(() => { vi.useFakeTimers(); vi.setSystemTime(new Date("2026-12-14T10:00:00Z")); });
afterEach(() => { vi.useRealTimers(); });

class Socket implements FeedSocket {
  onopen: (() => void) | null = null;
  onmessage: ((event: { data: unknown }) => void) | null = null;
  onclose: (() => void) | null = null;
  closed = false;
  close() { this.closed = true; }
  say(message: FeedMessage) { this.onmessage?.({ data: JSON.stringify(message) }); }
}

const snap = (feedVersion: number, states: Record<string, string> = {}): Snapshot => ({
  showVersion: 1, feedVersion,
  seats: ["A1", "A2", "A3"].map((seatId) => ({ seatId, state: (states[seatId] ?? "AVAILABLE") as "HELD" })),
});

function harness(mine: string[] = []) {
  const sockets: Socket[] = [];
  const answers: ((value: Snapshot | ApiError) => void)[] = [];
  let view: LiveView | null = null;
  const ripples: string[][] = [];
  let last: readonly string[] = [];
  const snapshot = vi.fn(() => new Promise<Snapshot>((resolve, reject) => {
    answers.push((v) => (v instanceof ApiError ? reject(v) : resolve(v)));
  }));
  const connect = vi.fn(async () => { const s = new Socket(); sockets.push(s); return s; });
  const watch = watchSeats({
    snapshot, connect, random: () => 0, mine: () => new Set(mine),
    emit: (next) => {
      view = next;
      if (next.changed !== last && next.changed.length) ripples.push([...next.changed]);
      last = next.changed;
    },
  });
  const tick = (ms = 0) => vi.advanceTimersByTimeAsync(ms);
  return {
    watch, sockets, snapshot, connect, ripples, tick,
    socket: () => sockets[sockets.length - 1],
    view: () => view!,
    state: (seat: string) => view!.map!.seats.get(seat)!.state,
    async answer(value: Snapshot | ApiError) { answers.shift()!(value); await tick(); },
    async open() { await tick(); sockets[sockets.length - 1].onopen!(); await tick(); },
  };
}

test("subscribes first, buffers, then drains what the snapshot does not hold", async () => {
  const h = harness();
  await h.open();
  expect(h.snapshot).toHaveBeenCalledTimes(1);
  h.socket().say({ feedVersion: 5, seatId: "A1", state: "HELD" });
  h.socket().say({ feedVersion: 6, seatId: "A2", state: "HELD" });
  await h.answer(snap(5, { A1: "HELD" }));
  expect(h.state("A2")).toBe("HELD");
  expect(h.view().map!.feedVersion).toBe(6);
  expect(h.view().live).toBe(true);
  await h.tick(1000);
  expect(h.snapshot).toHaveBeenCalledTimes(1);
});

test("applies live messages and reports them as one ripple, without your own seats", async () => {
  const h = harness(["A3"]);
  await h.open();
  await h.answer(snap(5));
  h.socket().say({ feedVersion: 6, seatId: "A1", state: "HELD" });
  h.socket().say({ feedVersion: 7, seatId: "A2", state: "HELD" });
  h.socket().say({ feedVersion: 8, seatId: "A3", state: "HELD" });
  await h.tick(100);
  expect(h.state("A2")).toBe("HELD");
  expect(h.ripples).toEqual([["A1", "A2"]]);
});

test("a gap asks for a new snapshot once, however many messages follow", async () => {
  const h = harness();
  await h.open();
  await h.answer(snap(5));
  await h.tick(2000);
  h.socket().say({ feedVersion: 7, seatId: "A1", state: "HELD" });
  h.socket().say({ feedVersion: 8, seatId: "A2", state: "HELD" });
  await h.tick(1000);
  expect(h.snapshot).toHaveBeenCalledTimes(2);
  await h.answer(snap(7, { A1: "HELD" }));
  expect(h.state("A2")).toBe("HELD");
  expect(h.view().map!.feedVersion).toBe(8);
  await h.tick(2000);
  expect(h.snapshot).toHaveBeenCalledTimes(2);
});

test("resync messages refetch, at most about once a second", async () => {
  const h = harness();
  await h.open();
  await h.answer(snap(5));
  h.socket().say({ feedVersion: 0, resync: true });
  await h.tick(100);
  expect(h.snapshot).toHaveBeenCalledTimes(1);
  await h.tick(900);
  expect(h.snapshot).toHaveBeenCalledTimes(2);
  // one that arrives while fetching is not covered by that fetch
  h.socket().say({ feedVersion: 0, resync: true });
  await h.answer(snap(5));
  await h.tick(1000);
  expect(h.snapshot).toHaveBeenCalledTimes(3);
});

test("a feed whose versions started again recovers after one resync", async () => {
  const h = harness();
  await h.open();
  await h.answer(snap(50));
  h.socket().say({ feedVersion: 51, seatId: "A1", state: "HELD" });
  await h.tick(2000);
  h.socket().say({ feedVersion: 1, seatId: "A2", state: "HELD" });
  await h.tick(1000);
  await h.answer(snap(1, { A2: "HELD" }));
  expect(h.view().map!.feedVersion).toBe(1);
  await h.tick(2000);
  expect(h.snapshot).toHaveBeenCalledTimes(2);
});

test("asks again every 30 seconds, because a hold that times out publishes nothing", async () => {
  const h = harness();
  await h.open();
  await h.answer(snap(5));
  await h.tick(29_000);
  expect(h.snapshot).toHaveBeenCalledTimes(1);
  await h.tick(1000);
  expect(h.snapshot).toHaveBeenCalledTimes(2);
});

test("frees a held seat when its time passes", async () => {
  const h = harness();
  await h.open();
  await h.answer(snap(5));
  h.socket().say({ feedVersion: 6, seatId: "A1", state: "HELD", expiresAt: "2026-12-14T10:00:02Z" });
  await h.tick(1000);
  expect(h.state("A1")).toBe("HELD");
  await h.tick(2000);
  expect(h.state("A1")).toBe("AVAILABLE");
});

test("reconnects after 1, 2, 4 and 8 seconds and polls meanwhile", async () => {
  const h = harness();
  h.snapshot.mockImplementation(async () => snap(5));
  await h.open();
  for (const [n, seconds] of [1, 2, 4, 8, 8].entries()) {
    h.socket().onclose!();
    expect(h.view().live).toBe(false);
    await h.tick(seconds * 1000 - 1);
    expect(h.connect).toHaveBeenCalledTimes(n + 1);
    await h.tick(1);
    expect(h.connect).toHaveBeenCalledTimes(n + 2);
  }
  expect(h.snapshot.mock.calls.length).toBeGreaterThan(3);
});

test("a gateway that opens and then closes a refused feed still backs off", async () => {
  const h = harness();
  h.snapshot.mockImplementation(async () => snap(5));
  for (const [n, seconds] of [1, 2, 4].entries()) {
    await h.open();
    h.socket().onclose!();
    await h.tick(seconds * 1000 - 1);
    expect(h.connect).toHaveBeenCalledTimes(n + 1);
    await h.tick(1);
    expect(h.connect).toHaveBeenCalledTimes(n + 2);
  }
  // one that stayed up starts over at a second
  await h.open();
  await h.tick(11_000);
  h.socket().onclose!();
  await h.tick(1000);
  expect(h.connect).toHaveBeenCalledTimes(5);
});

test("without a socket the map still loads, and a failure is reported and retried", async () => {
  const h = harness();
  await h.tick();
  h.socket().onclose!();
  await h.tick();
  expect(h.snapshot).toHaveBeenCalledTimes(1);
  await h.answer(new ApiError(503, "REDIS_UNAVAILABLE", {}));
  expect(h.view().map).toBeNull();
  expect(h.view().error?.code).toBe("REDIS_UNAVAILABLE");
  await h.tick(5000);
  await h.answer(snap(5));
  expect(h.view().error).toBeNull();
  expect(h.view().map!.seats.size).toBe(3);
});

test("stop closes the socket and nothing runs on", async () => {
  const h = harness();
  await h.open();
  await h.answer(snap(5));
  h.watch.stop();
  expect(h.socket().closed).toBe(true);
  await h.tick(60_000);
  expect(h.snapshot).toHaveBeenCalledTimes(1);
  expect(h.connect).toHaveBeenCalledTimes(1);
});
