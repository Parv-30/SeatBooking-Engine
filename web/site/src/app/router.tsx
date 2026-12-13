import { createBrowserRouter } from "react-router";
import { AuthCallbackPage } from "../pages/AuthCallbackPage";
import { BookedPage } from "../pages/BookedPage";
import { BrowsePage } from "../pages/BrowsePage";
import { CheckoutPage } from "../pages/CheckoutPage";
import { HomePage } from "../pages/HomePage";
import { MoviePage } from "../pages/MoviePage";
import { NotFoundPage } from "../pages/NotFoundPage";
import { SeatPickerPage } from "../pages/SeatPickerPage";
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
      { path: "/bookings/:bookingId", element: <BookedPage /> },
      { path: "/auth/callback", element: <AuthCallbackPage /> },
      { path: "*", element: <NotFoundPage /> },
    ],
  },
]);
