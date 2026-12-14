import { createBrowserRouter } from "react-router";
import { AuthCallbackPage } from "../pages/AuthCallbackPage";
import { BookingsPage } from "../pages/BookingsPage";
import { BrowsePage } from "../pages/BrowsePage";
import { CheckoutPage } from "../pages/CheckoutPage";
import { HomePage } from "../pages/HomePage";
import { MoviePage } from "../pages/MoviePage";
import { NotFoundPage } from "../pages/NotFoundPage";
import { ProfilePage } from "../pages/ProfilePage";
import { SeatPickerPage } from "../pages/SeatPickerPage";
import { TicketPage } from "../pages/TicketPage";
import { WaitingRoomPage } from "../pages/WaitingRoomPage";
import { Layout } from "./Layout";

export const router = createBrowserRouter([
  {
    element: <Layout />,
    children: [
      { path: "/", element: <HomePage /> },
      { path: "/movies", element: <BrowsePage /> },
      { path: "/movies/:movieId", element: <MoviePage /> },
      { path: "/shows/:showId", element: <SeatPickerPage /> },
      { path: "/shows/:showId/queue", element: <WaitingRoomPage /> },
      { path: "/checkout/:bookingId", element: <CheckoutPage /> },
      { path: "/bookings", element: <BookingsPage /> },
      { path: "/bookings/:bookingId", element: <TicketPage /> },
      { path: "/profile", element: <ProfilePage /> },
      { path: "/auth/callback", element: <AuthCallbackPage /> },
      { path: "*", element: <NotFoundPage /> },
    ],
  },
]);
