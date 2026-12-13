import { createBrowserRouter, redirect } from "react-router";
import { AuthCallbackPage } from "../pages/AuthCallbackPage";
import { BrowsePage } from "../pages/BrowsePage";
import { HomePage } from "../pages/HomePage";
import { MoviePage } from "../pages/MoviePage";
import { NotFoundPage } from "../pages/NotFoundPage";
import { SeatPickerPage } from "../pages/SeatPickerPage";
import { Layout } from "./Layout";

export const router = createBrowserRouter([
  {
    element: <Layout />,
    children: [
      { path: "/", element: <HomePage /> },
      { path: "/movies", element: <BrowsePage /> },
      { path: "/movies/:movieId", element: <MoviePage /> },
      { path: "/shows/:showId", element: <SeatPickerPage /> },
      // Task 5 puts the waiting room here
      { path: "/shows/:showId/queue", loader: ({ params }) => redirect(`/shows/${params.showId}`) },
      { path: "/auth/callback", element: <AuthCallbackPage /> },
      { path: "*", element: <NotFoundPage /> },
    ],
  },
]);
