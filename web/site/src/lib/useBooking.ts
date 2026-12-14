/* One booking on a page, asked for again while it can still change. */
import { useEffect, useEffectEvent, useRef, useState } from "react";
import { getBooking, type Booking } from "../api/bookings";
import { ApiError } from "../api/http";
import { useAuth } from "../auth/auth";
import { type BookingView, watchBooking } from "./bookingWatch";

export function useBooking(bookingId: string) {
  const { token } = useAuth();
  const [view, setView] = useState<BookingView>({ shaky: false });
  const watch = useRef<ReturnType<typeof watchBooking> | null>(null);

  const read = useEffectEvent(async () => {
    const bearer = await token();
    if (!bearer) throw new ApiError(401, "UNAUTHORIZED", {});
    return getBooking(bearer, bookingId);
  });
  useEffect(() => {
    const started = watchBooking({ get: () => read(), emit: setView });
    watch.current = started;
    return () => started.stop();
  }, [bookingId]);

  return {
    ...view,
    set: (booking: Booking) => watch.current?.set(booking),
    check: () => watch.current?.check(),
  };
}
