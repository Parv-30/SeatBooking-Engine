/* Keeps one show's seat map true: the feed, the snapshots and the clock. No React, so it can be tested. */
import { ApiError } from "../api/http";
import type { FeedMessage, Snapshot } from "../api/seats";
import { apply, expire, fromSnapshot, type LiveMap } from "./seatFeed";

export interface FeedSocket {
  onopen: ((...args: never[]) => void) | null;
  onmessage: ((event: { data: unknown }) => void) | null;
  onclose: ((...args: never[]) => void) | null;
  close(): void;
}

export interface LiveView {
  map: LiveMap | null;
  /** Seats other people just changed; replaced, never mutated, when there is a new batch. */
  changed: readonly string[];
  /** The feed socket is up. */
  live: boolean;
  /** Why the last snapshot could not be had. */
  error: ApiError | null;
}

interface Deps {
  snapshot(): Promise<Snapshot>;
  connect(): Promise<FeedSocket>;
  emit(view: LiveView): void;
  /** Your own held seats, which do not ripple. */
  mine(): ReadonlySet<string>;
  random?(): number;
}

const POLL_LIVE = 30_000; // a hold that times out publishes nothing
const POLL_DOWN = 5000;
const RESYNC_GAP = 1000; // snapshots no closer together than this
const BATCH = 40;
const KEPT = 200;

export function watchSeats({ snapshot, connect, emit, mine, random = Math.random }: Deps) {
  let map: LiveMap | null = null;
  let changed: readonly string[] = [];
  let error: ApiError | null = null;
  let socket: FeedSocket | null = null;
  let live = false;
  let openedAt = 0;
  let attempts = 0;
  let stopped = false;

  let fetching = false;
  let fetchedAt = -RESYNC_GAP;
  /** Set while a further snapshot is already owed. */
  let owed = false;
  // recent messages, to bring a snapshot that is a little old up to date
  let recent: { m: FeedMessage; n: number }[] = [];
  let count = 0;
  let pending = new Set<string>();

  let next: ReturnType<typeof setTimeout> | undefined;
  let retry: ReturnType<typeof setTimeout> | undefined;
  let flush: ReturnType<typeof setTimeout> | undefined;

  const publish = () => emit({ map, changed, live, error });

  const publishSoon = () => {
    flush ??= setTimeout(() => {
      flush = undefined;
      if (pending.size) {
        changed = [...pending];
        pending = new Set();
      }
      publish();
    }, BATCH);
  };

  let due = 0;
  const schedule = (delay: number) => {
    due = Date.now() + delay;
    clearTimeout(next);
    next = setTimeout(() => void refresh(), delay);
  };

  const soon = () => Math.max(0, fetchedAt + RESYNC_GAP - Date.now()) + random() * 300;

  /** The map may be wrong: fetch again shortly, once, and not sooner than a failure allows. */
  const resync = () => {
    if (owed || error) return;
    owed = true;
    if (!fetching) schedule(soon());
  };

  async function refresh() {
    if (stopped || fetching) return;
    clearTimeout(next);
    fetching = true;
    owed = false;
    fetchedAt = Date.now();
    const since = count;
    try {
      const fresh = fromSnapshot(await snapshot());
      if (stopped) return;
      let caught = fresh;
      for (const { m, n } of recent) {
        // a resync from before this snapshot was asked for is answered by it
        if (m.resync) { if (n >= since) owed = true; continue; }
        const r = apply(caught, m, true);
        if (r.resync) { owed = true; break; }
        caught = r.map;
      }
      map = caught;
      error = null;
    } catch (cause) {
      if (stopped) return;
      error = cause instanceof ApiError ? cause : new ApiError(0, "UNAVAILABLE", {});
      owed = false;
    }
    fetching = false;
    publish();
    schedule(owed ? soon() : error || !live ? POLL_DOWN : POLL_LIVE);
  }

  function receive(data: unknown) {
    let m: FeedMessage;
    try {
      m = JSON.parse(String(data)) as FeedMessage;
    } catch {
      return;
    }
    // versions that start again make what was kept meaningless
    if (m.resync || (recent.length && m.feedVersion <= recent[recent.length - 1].m.feedVersion)) recent = [];
    recent.push({ m, n: count++ });
    if (recent.length > KEPT) recent.shift();
    if (!map) return;
    const r = apply(map, m);
    if (r.resync) {
      // while a fetch is out, its drain decides
      if (!fetching || m.resync) resync();
      return;
    }
    const seatId = m.seatId!;
    if (map.seats.get(seatId)?.state !== m.state && !mine().has(seatId)) pending.add(seatId);
    map = r.map;
    publishSoon();
  }

  function down() {
    socket = null;
    if (stopped) return;
    if (live && Date.now() - openedAt > 10_000) attempts = 0;
    live = false;
    recent = [];
    const wait = Math.min(8, 2 ** attempts++) * 1000 + random() * 500;
    retry = setTimeout(open, wait);
    publish();
    // only ever sooner: a feed that keeps dropping must not keep putting the poll off
    const poll = map || error ? POLL_DOWN : 0;
    if (!fetching && due > Date.now() + poll) schedule(poll);
  }

  function open() {
    connect().then((s) => {
      if (stopped) return s.close();
      socket = s;
      s.onopen = () => {
        live = true;
        openedAt = Date.now();
        publish();
        // everything before the subscription is in this snapshot, everything after comes by message
        if (fetching) owed = true;
        else schedule(map ? soon() : 0);
      };
      s.onmessage = (event) => receive(event.data);
      s.onclose = down;
    }, down);
  }

  const sweep = setInterval(() => {
    if (!map) return;
    const after = expire(map, Date.now());
    if (after === map) return;
    map = after;
    publish();
  }, 1000);
  // a socket that neither opens nor fails must not leave the page empty
  schedule(2000);
  open();

  return {
    refresh: () => void refresh(),
    stop() {
      stopped = true;
      clearTimeout(next);
      clearTimeout(retry);
      clearTimeout(flush);
      clearInterval(sweep);
      if (socket) {
        socket.onopen = socket.onmessage = socket.onclose = null;
        socket.close();
      }
    },
  };
}
