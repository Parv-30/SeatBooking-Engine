import { useCallback, useEffect, useEffectEvent, useRef, useState } from "react";
import { feedSocket, snapshot } from "../api/seats";
import { ApiError } from "../api/http";
import { type FeedSocket, type LiveView, watchSeats } from "./liveSeats";

const EMPTY: LiveView = { map: null, changed: [], live: false, error: null };

interface Options {
  /** Off for the sample films, which have no box office behind them. */
  enabled: boolean;
  token(): Promise<string | null>;
  /** Your own seats, which do not ripple. */
  mine: ReadonlySet<string>;
}

export function useLiveSeats(showId: string, { enabled, token, mine }: Options) {
  const [view, setView] = useState<LiveView>(EMPTY);
  const watch = useRef<ReturnType<typeof watchSeats> | null>(null);
  const own = useEffectEvent(() => mine);
  const bearer = useEffectEvent(async () => {
    const value = await token();
    if (!value) throw new ApiError(401, "UNAUTHORIZED", {});
    return value;
  });

  useEffect(() => {
    if (!enabled) return;
    const visible = () => { if (!document.hidden) watch.current?.refresh(); };
    // deferred, so that a mount that is undone at once opens nothing
    const start = setTimeout(() => {
      watch.current = watchSeats({
        snapshot: async () => snapshot(showId, await bearer()),
        // the DOM's handler types name the event classes; only `data` is read
        connect: async () => feedSocket(showId, await bearer()) as FeedSocket,
        emit: setView,
        mine: () => own(),
      });
    });
    document.addEventListener("visibilitychange", visible);
    return () => {
      clearTimeout(start);
      document.removeEventListener("visibilitychange", visible);
      watch.current?.stop();
      watch.current = null;
    };
  }, [showId, enabled]);

  const reload = useCallback(() => watch.current?.refresh(), []);
  return { ...view, reload };
}
