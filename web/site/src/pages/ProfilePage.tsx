/* The account: name large, every booking in a plain table, and Keycloak's own page for changing anything. */
import { Link } from "react-router";
import { ACCOUNT_URL, RequireAuth, useAuth } from "../auth/auth";
import { Failed } from "../components/State";
import { useCredit, useShows } from "../data/store";
import { dayName } from "../lib/format";
import { statusWords } from "../lib/history";
import { formatPaise } from "../lib/money";
import { useBookings } from "../lib/useBookings";
import "./ProfilePage.css";

function History() {
  const { bookings, error, shaky, check } = useBookings();
  const shows = useShows(bookings?.map((b) => b.showId) ?? []);
  useCredit([...shows.values()].find((s) => s.attribution)?.attribution);

  if (!bookings) {
    if (error && error.status !== 401) return <Failed what="Your bookings" onRetry={check} />;
    return (
      <p className="profile-note" role="status">
        {shaky ? "The box office is not answering. Asking again." : "Loading your bookings."}
      </p>
    );
  }
  if (bookings.length === 0) {
    return <p className="profile-note">No bookings yet. <Link to="/movies" viewTransition>All films</Link></p>;
  }
  return (
    <table>
      <thead>
        <tr><th>Show date</th><th>Film</th><th>Seats</th><th className="amount">Amount</th><th>Status</th></tr>
      </thead>
      <tbody>
        {bookings.map((booking) => {
          const show = shows.get(booking.showId)?.show;
          return (
            <tr key={booking.bookingId}>
              <td>{dayName(booking.showStartsAt, show?.venueTz ?? "Asia/Kolkata")}</td>
              <td>
                <Link to={`/bookings/${booking.bookingId}`} viewTransition>{show?.movieTitle ?? "Your booking"}</Link>
              </td>
              <td className="num">{booking.seats.map((s) => s.seatId).join(", ")}</td>
              <td className="amount num">{formatPaise(booking.amountPaise)}</td>
              <td>{statusWords(booking)}</td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

function Profile() {
  const { user, signOut } = useAuth();
  if (!user) return null;
  return (
    <main className="profile">
      <header>
        <span className="profile-shapes" aria-hidden="true"><i /><i /><i /></span>
        <h1>{user.fullName}</h1>
        <p>{user.email}</p>
        <div className="profile-actions">
          <a className="button quiet" href={ACCOUNT_URL}>Edit account</a>
          <button type="button" className="button quiet" onClick={signOut}>Sign out</button>
        </div>
      </header>
      <section aria-labelledby="history">
        <h2 id="history">Booking history</h2>
        {/* keyed by the account, so the next one never sees this list */}
        <History key={user.id} />
      </section>
    </main>
  );
}

export function ProfilePage() {
  return (
    <RequireAuth>
      <Profile />
    </RequireAuth>
  );
}
