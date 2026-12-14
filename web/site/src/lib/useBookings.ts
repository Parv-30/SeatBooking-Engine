/* The customer's bookings on a page. Held in the page only: the next account in this tab starts empty. */
import { useCallback, useEffect, useEffectEvent, useRef, useState } from "react";
import { type Booking, listBookings } from "../api/bookings";
import { ApiError } from "../api/http";
import { useAuth } from "../auth/auth";
import { type ListView, watchBookings } from "./listWatch";

export function useBookings() {
  const { token, signIn } = useAuth();
  const [view, setView] = useState<ListView>({ shaky: false });
  const watch = useRef<ReturnType<typeof watchBookings> | null>(null);

  const read = useEffectEvent(async () => {
    const bearer = await token();
    if (!bearer) throw new ApiError(401, "UNAUTHORIZED", {});
    return listBookings(bearer);
  });
  useEffect(() => {
    const started = watchBookings({ get: () => read(), emit: setView });
    watch.current = started;
    return () => started.stop();
  }, []);

  const signedOut = view.error?.status === 401;
  useEffect(() => { if (signedOut) signIn(); }, [signedOut, signIn]);

  const set = useCallback((booking: Booking) => watch.current?.set(booking), []);
  const check = useCallback(() => watch.current?.check(), []);
  return { ...view, set, check };
}
