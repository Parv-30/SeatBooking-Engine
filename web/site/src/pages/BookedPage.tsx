/* Where a confirmed payment lands. A stand-in until the ticket page takes this address. */
import { Link, Navigate, useLocation, useParams } from "react-router";
import { Notice } from "../components/State";

export function BookedPage() {
  const { bookingId = "" } = useParams();
  const fresh = (useLocation().state as { fresh?: boolean } | null)?.fresh;
  // only checkout knows the booking is confirmed; anyone else is shown where it stands
  if (!fresh) return <Navigate to={`/checkout/${bookingId}`} replace />;
  return (
    <main className="notice-page">
      <Notice title="Your seats are booked" action={<Link to="/movies" viewTransition className="button">All films</Link>}>
        Your tickets are on their way to your email.
      </Notice>
    </main>
  );
}
