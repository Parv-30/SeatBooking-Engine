import "@fontsource-variable/bricolage-grotesque/standard.css";
import "@fontsource-variable/schibsted-grotesk";
import "../../src/styles/tokens.css";
import "../../src/styles/base.css";
import "./admin.css";
import { MotionConfig } from "motion/react";
import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { createBrowserRouter, Link } from "react-router";
import { RouterProvider } from "react-router/dom";
import { Notice } from "../../src/components/State";
import { AuthProvider } from "./auth";
import { Layout } from "./Layout";
import { CallbackPage } from "./pages/CallbackPage";
import { MoneyPage } from "./pages/MoneyPage";
import { PolicyPage } from "./pages/PolicyPage";
import { RefundsPage } from "./pages/RefundsPage";
import { SearchPage } from "./pages/SearchPage";
import { ShowsPage } from "./pages/ShowsPage";
import { TracePage } from "./pages/TracePage";

const notFound = (
  <main className="notice-page">
    <Notice title="That page does not exist"
      action={<Link to="/" viewTransition className="button">Back to search</Link>} />
  </main>
);

const router = createBrowserRouter(
  [
    { path: "/auth/callback", element: <CallbackPage /> },
    {
      element: <Layout />,
      children: [
        { path: "/", element: <SearchPage /> },
        { path: "/bookings/:bookingId", element: <TracePage /> },
        { path: "/bookings/:bookingId/money", element: <MoneyPage /> },
        { path: "/refunds", element: <RefundsPage /> },
        { path: "/policy", element: <PolicyPage /> },
        { path: "/shows", element: <ShowsPage /> },
        { path: "*", element: notFound },
      ],
    },
  ],
  { basename: import.meta.env.BASE_URL }, // with its slash: a reload of /admin would miss the dev server's base
);

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <MotionConfig reducedMotion="user">
      <AuthProvider>
        <RouterProvider router={router} />
      </AuthProvider>
    </MotionConfig>
  </StrictMode>,
);
