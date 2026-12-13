import { createBrowserRouter } from "react-router";
import { HomePage } from "../pages/HomePage";
import { SeatPickerPage } from "../pages/SeatPickerPage";
import { Layout } from "./Layout";

export const router = createBrowserRouter([
  {
    element: <Layout />,
    children: [
      { path: "/", element: <HomePage /> },
      { path: "/shows/:showId", element: <SeatPickerPage /> },
      { path: "*", element: <HomePage /> },
    ],
  },
]);
