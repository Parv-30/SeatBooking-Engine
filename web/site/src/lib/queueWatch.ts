/* One place in the waiting room: join, keep asking, and know when to stop. No React, so it can be tested. */
import { ApiError } from "../api/http";
import type { QueueStatus } from "../api/queue";

export type QueueView =
  | { phase: "joining" }
  | { phase: "queued"; position: number; queueSize: number; waitSeconds: number; served: number; shaky: boolean }
  | { phase: "cooldown"; until: number }
  | { phase: "retrying"; full: boolean }
  | { phase: "out" }
  | { phase: "failed" }
  | { phase: "admitted"; admissionToken: string; expiresAt: string };

interface Deps {
  join(): Promise<QueueStatus>;
  status(): Promise<QueueStatus>;
  emit(view: QueueView): void;
}

const EVERY = 2000;

export function watchQueue({ join, status, emit }: Deps) {
  let view: QueueView = { phase: "joining" };
  let timer: ReturnType<typeof setTimeout> | undefined;
  let current: Promise<void> = Promise.resolve();
  let stopped = false;
  let first = 0;
  let rejoined = false;

  const show = (next: QueueView) => emit((view = next));
  const later = (step: () => Promise<void>, ms: number) => {
    timer = setTimeout(() => { current = step(); }, ms);
  };

  function answer(reply: QueueStatus) {
    if (reply.admitted && reply.admissionToken && reply.expiresAt) {
      show({ phase: "admitted", admissionToken: reply.admissionToken, expiresAt: reply.expiresAt });
      return;
    }
    const position = reply.position ?? 1;
    first ||= position;
    show({
      phase: "queued", position, queueSize: reply.queueSize ?? position,
      waitSeconds: reply.estimatedWaitSeconds ?? 0, served: Math.max(0, first - position), shaky: false,
    });
    later(ask, EVERY);
  }

  function refused(cause: unknown, step: () => Promise<void>) {
    const { status: http, code, body } = cause instanceof ApiError ? cause : new ApiError(0, "UNAVAILABLE", {});
    const after = typeof body.retryAfterSeconds === "number" ? body.retryAfterSeconds : 5;
    if (code === "REJOIN_COOLDOWN") {
      show({ phase: "cooldown", until: Date.now() + after * 1000 });
      later(enter, after * 1000);
    } else if (http === 0 || http === 429 || http >= 500) {
      show(view.phase === "queued" ? { ...view, shaky: true } : { phase: "retrying", full: code === "QUEUE_FULL" });
      later(step, after * 1000);
    } else {
      show({ phase: "failed" });
    }
  }

  async function enter() {
    try {
      const reply = await join();
      if (!stopped) answer(reply);
    } catch (cause) {
      if (!stopped) refused(cause, enter);
    }
  }

  async function ask() {
    try {
      const reply = await status();
      if (stopped) return;
      rejoined = false;
      answer(reply);
    } catch (cause) {
      if (stopped) return;
      if (!(cause instanceof ApiError) || cause.code !== "NOT_IN_QUEUE") return refused(cause, ask);
      if (rejoined) return show({ phase: "out" });
      rejoined = true;
      first = 0;
      await enter();
    }
  }

  emit(view);
  current = enter();

  return {
    rejoin() {
      clearTimeout(timer);
      rejoined = false;
      first = 0;
      show({ phase: "joining" });
      current = enter();
    },
    /** Resolves when nothing is in flight, so that leaving cannot be overtaken by a join. */
    stop() {
      stopped = true;
      clearTimeout(timer);
      return current;
    },
  };
}

const MOST = 40;

/**
 * Keys for the dots ahead of you, front of the line first. As `served` grows the front ones leave, the rest move up and,
 * in a long line, new ones join next to you.
 */
export function dotKeys(position: number, served: number): number[] {
  return Array.from({ length: Math.min(Math.max(position - 1, 0), MOST) }, (_, i) => served + i);
}

export function waitText(seconds: number) {
  if (seconds < 60) return "Less than a minute";
  const minutes = Math.ceil(seconds / 60);
  return minutes === 1 ? "About 1 minute" : `About ${minutes} minutes`;
}

export function ordinal(n: number) {
  const teen = n % 100 >= 11 && n % 100 <= 13;
  return `${n}${(!teen && ["th", "st", "nd", "rd"][n % 10]) || "th"}`;
}
