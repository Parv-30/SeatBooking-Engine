/* A small read cache: a page that was seen shows at once, so a poster has somewhere to shrink back to. */
import { useEffect, useEffectEvent, useState, useSyncExternalStore } from "react";
import { ApiError } from "../api/http";
import type { Sourced } from "./listing";

interface Entry { data?: unknown; sample?: boolean; error?: ApiError }

const entries = new Map<string, Entry>();
const running = new Set<string>();
const listeners = new Set<() => void>();
const meta = { sample: false, attribution: null as string | null, round: 0 };
const EMPTY: Entry = {};

const subscribe = (listener: () => void) => {
  listeners.add(listener);
  return () => { listeners.delete(listener); };
};
const emit = () => listeners.forEach((listener) => listener());

function fetchInto(key: string, loader: () => Promise<Sourced<unknown>>) {
  if (running.has(key)) return;
  running.add(key);
  if (entries.get(key)?.error) {
    entries.set(key, { ...entries.get(key), error: undefined });
    emit();
  }
  loader()
    .then(({ value, sample }) => {
      entries.set(key, { data: value, sample });
      meta.sample = sample;
    })
    .catch((error: unknown) => {
      // what was already shown stays; a page with nothing shows the error
      entries.set(key, {
        ...entries.get(key), error: error instanceof ApiError ? error : new ApiError(0, "UNAVAILABLE", {}),
      });
      if (!(error instanceof ApiError)) console.error(error);
    })
    .finally(() => {
      running.delete(key);
      emit();
    });
}

/** Ask everything on screen again. */
export function reload() {
  meta.round++;
  emit();
}

/** Something already in hand, such as a film from a list, shown while its own page loads. */
export function prime(key: string, data: unknown, sample: boolean) {
  if (!entries.has(key)) entries.set(key, { data, sample });
}

interface Options {
  /** Keep showing the last answer while a new key loads. */
  keepPrevious?: boolean;
}

export function useLoad<T>(key: string, loader: () => Promise<Sourced<T>>, options: Options = {}) {
  const entry = useSyncExternalStore(subscribe, () => entries.get(key) ?? EMPTY);
  const round = useSyncExternalStore(subscribe, () => meta.round);
  const load = useEffectEvent(() => fetchInto(key, loader));
  useEffect(() => { load(); }, [key, round]);

  const data = entry.data as T | undefined;
  const [last, setLast] = useState(data);
  if (data !== undefined && data !== last) setLast(data);
  const stale = data === undefined && !entry.error && options.keepPrevious;

  return {
    data: stale ? last : data,
    stale: !!stale && last !== undefined,
    sample: !!entry.sample,
    error: data === undefined ? entry.error : undefined,
    retry: () => fetchInto(key, loader),
  };
}

/** True while what is on screen comes from the samples. */
export const useSampleMode = () => useSyncExternalStore(subscribe, () => meta.sample);

export const useAttribution = () => useSyncExternalStore(subscribe, () => meta.attribution);

/** A page's credit line, shown in the footer while the page is up. */
export function useCredit(attribution: string | null | undefined) {
  useEffect(() => {
    if (!attribution) return;
    meta.attribution = attribution;
    emit();
    return () => {
      meta.attribution = null;
      emit();
    };
  }, [attribution]);
}
