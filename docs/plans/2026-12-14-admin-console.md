# Hidden Admin Console Implementation Plan (sub-project 7)

**Goal:** A desktop admin console at `/admin` for audit search, booking trace, escalated refunds, refund policy and adding a show, with every action audited and the role checked in each service.

**Architecture:** A second Vite entry inside `web/site` (`web/site/admin`, own `index.html`, own build in `dist-admin`, port 5174) that reuses the site's tokens, styles, components and motion and ships none of its code in the site bundle. It calls the gateway, which gains explicit `/admin/v1/*` routes; Audit, Payment and Catalog authorise and audit themselves.

**Tech Stack:** React 19, React Router 8, oidc-client-ts, motion (all already in `web/site`); Spring Cloud Gateway; Java 21 / Spring Boot (Payment, Catalog, platform library); Go (Audit is used as it is).

**Spec:** `docs/design/2026-12-06-booking-engine-design.md` sections 7, 8.1, 9 and 13; `docs/project-rules.md` sections 2, 3, 10, 11; `docs/deferred-scope.md`; `web/DESIGN.md`.

## Global Constraints

- Desktop only (`min-width: 1100px`, already in `base.css`). Same design and UX as the website: its tokens, components and motion. No new design direction, no new web dependency, no icon library.
- Plain words. No em-dashes or en-dashes in visible text.
- `/admin` is unlinked from the site and is a separate bundle. Hiding is not the control: every service checks the `admin` role itself (project-rules.md invariant 12). The gateway does not check roles, so that refusals reach the service and are audited.
- Every admin action is audited, reads included. Writes are idempotent on a client key (invariant 6) and publish through the outbox (invariant 7).
- No change to the event envelope, the audit DB grants, the refund slab defaults or the Ledger contract. A new event type with its payload schema is additive and allowed.
- No card data, names or e-mail addresses in any admin answer, log or event. Customer ids stay masked (no unmask).
- A customer id typed into a search is never put in the console's URL or in browser storage.
- Cut and not to be re-added: unmask, search by seat/time/type, admin cancel, show cancel or reschedule, editing a show, venue or screen editing, dashboards, door scanning, wallet.
- Another change may be in progress in `services/notification` and `deploy/compose/keycloak`. This plan touches neither.

## Scope

**Recommended (this plan):** audit search, booking trace, escalated refunds with retry, view and publish the refund policy, add one show.

**Cut options, in the order to drop them if time is short:**
1. Task 6 (shows). Nothing else depends on it.
2. The retry screen of Task 4 (keep the two read endpoints out too; keep the platform parts, Task 5 needs them).
3. The server-side recent sign-in check (Task 4, `RecentLogin`), leaving only the console's own prompt.

**Not in this plan:** dead-letter replay (open question 1).

## Backend gaps this plan closes

| Gap | Task |
|---|---|
| Gateway routes nothing under `/admin`; CORS does not allow `http://localhost:5174` | 1 |
| Keycloak client `seatflow-admin` has no post-logout redirect | 1 |
| Payment has no list of escalated refunds (`RefundStore.escalated` is used by a test only) | 4 |
| No admin read of the Java services is audited | 4 |
| "Re-auth for sensitive actions" (spec 9) is enforced nowhere | 4 |
| No admin read of the active refund policy (only the Booking-only internal one) | 5 |
| Catalog has no admin API | 6 |

## Gaps left open (not built here)

- Dead-letter replay: nothing exists (`docs/deferred-scope.md` row 11).
- Spec 8.3 "mismatches surface in the admin console": reconciliation is a command and stores no results.
- No endpoint to list escalated voids (the existing `retry-void` stays API only), to acknowledge an escalation or quarantined webhook (K10 stays at exit 1), to requeue a `STUCK` confirm step, or to requeue an `UNDELIVERABLE` notification.
- A booking timeline stops at 500 rows.
- Searching by customer needs the full id, which the console never shows.
- Gateway refusals (401, 429) are logs only, as spec 8.1 states.

## Open questions for the owner

| # | Question | Recommendation |
|---|---|---|
| 1 | Build dead-letter replay? It must produce to Kafka straight from a request handler, which breaks invariant 7 ("never publish to Kafka directly from request handlers"). The alternative, an outbox in Audit, needs new audit-role grants. | Cut. Keep the Kafka tools. Today only invalid or impossible events are dead-lettered, and replaying one dead-letters it again. |
| 2 | Enforce a sign-in not older than 5 minutes in the services for retry and publish? | Yes. Task 4 builds it. |
| 3 | Include adding a show (deferred-scope row 18, create only)? | Yes, create only, no venue or screen editing. |
| 4 | Put the console in `web/site/admin` and remove the empty `web/admin`? | Yes. One lockfile, one CI job, no copied design files, still a separate bundle. |

## File structure

```
web/site/
  vite.admin.config.ts            second Vite build: root admin/, base /admin/, port 5174, out dist-admin
  admin/index.html
  admin/src/main.tsx              fonts, shared styles, router (basename /admin)
  admin/src/admin.css             only what the site has no class for: page, table, form
  admin/src/auth.tsx              seatflow-admin sign-in, role gate, recent sign-in prompt
  admin/src/Layout.tsx            the site's nav bar with Search, Refunds, Policy, Shows
  admin/src/useApi.ts             request() with the admin token
  admin/src/lib/{claims,audit,policy,show,words}.ts   pure, unit tested
  admin/src/pages/{SearchPage,TracePage,RefundsPage,PolicyPage,ShowsPage}.tsx
services/gateway/src/main/resources/application.yml   three admin routes, CORS origin
libs/platform/java/.../admin/     AdminGuard.viewed, RecentLogin
libs/events                       AdminViewed payload schema
services/payment/.../api/AdminController.java         two GETs, recent sign-in
services/catalog/.../show/AdminShows.java, api/AdminShowController.java
tools/checks/admin.sh
```

---

### Task 1: Open the admin paths (gateway, CORS, sign-out)

**Files:**
- Modify: `services/gateway/src/main/resources/application.yml`
- Modify: `services/gateway/src/test/java/dev/seatflow/gateway/GatewayIT.java`
- Modify: `deploy/compose/docker-compose.yml` (gateway `environment`), `deploy/compose/.env.example:16`
- Modify: `tools/keycloak/seed-dev-users.sh`

**Interfaces:**
- Produces, through `http://localhost:8088` with a token, from origin `http://localhost:5174`: `/admin/v1/audit/**` to Audit; `/admin/v1/refunds/**`, `/admin/v1/refund-policies/**`, `/admin/v1/payments/**` to Payment; `/admin/v1/catalog/**` to Catalog.

- [ ] **Step 1: Write the failing test.** In `GatewayIT.start` add two stubs to the argument list, and add the test:

```java
// in start(), after "--BOOKING_URL=" + stub("booking")
"--AUDIT_URL=" + stub("audit"), "--PAYMENT_URL=" + stub("payment")
```

```java
    @Test
    void adminPathsNeedATokenAndGoToTheOwningService() throws Exception {
        String bearer = bearer("u-admin");
        for (String[] c : new String[][] {
            {"GET", "/v1/movies", "catalog"}, {"GET", "/admin/v1/audit/events?showId=s1", "audit"},
            {"GET", "/admin/v1/audit/bookings/b1/timeline", "audit"}, {"GET", "/admin/v1/refunds/escalated", "payment"},
            {"POST", "/admin/v1/refunds/r1/retry", "payment"}, {"GET", "/admin/v1/refund-policies/active", "payment"},
            {"POST", "/admin/v1/refund-policies", "payment"}, {"GET", "/admin/v1/catalog/screens", "catalog"},
            {"POST", "/admin/v1/catalog/shows", "catalog"}}) {
            assertThat(send(app, c[0], c[1], "Authorization", bearer).body()).as(c[0] + " " + c[1]).isEqualTo(c[2]);
        }
        assertThat(send(app, "GET", "/admin/v1/refunds/escalated").statusCode()).isEqualTo(401);
        assertThat(send(app, "GET", "/admin/v1/other", "Authorization", bearer).statusCode()).isEqualTo(404);
    }
```

The existing `internalAdminAndProviderPathsAreNotRouted` stays: `/admin/v1/policies` is still 404.

- [ ] **Step 2:** Run `mvn -B -q -pl services/gateway -am verify`. Expected: the new test FAILS (404 instead of `audit`). Needs Docker for Redis.

- [ ] **Step 3: Add the routes** after the `checkout` route:

```yaml
            # admin console: the gateway only authenticates; each service checks the admin role and audits a refusal
            - id: admin-audit
              uri: ${AUDIT_URL:http://audit:8080}
              predicates:
                - Path=/admin/v1/audit/**
              filters:
                - name: RequestRateLimiter
                  args: {redis-rate-limiter.replenishRate: 10, redis-rate-limiter.burstCapacity: 20, key-resolver: "#{@caller}"}
            - id: admin-payment
              uri: ${PAYMENT_URL:http://payment:8080}
              predicates:
                - Path=/admin/v1/refunds/**,/admin/v1/refund-policies,/admin/v1/refund-policies/**,/admin/v1/payments/**
              filters:
                - name: RequestRateLimiter
                  args: {redis-rate-limiter.replenishRate: 10, redis-rate-limiter.burstCapacity: 20, key-resolver: "#{@caller}"}
            - id: admin-catalog
              uri: ${CATALOG_URL:http://catalog:8080}
              predicates:
                - Path=/admin/v1/catalog/**
              filters:
                - name: RequestRateLimiter
                  args: {redis-rate-limiter.replenishRate: 10, redis-rate-limiter.burstCapacity: 20, key-resolver: "#{@caller}"}
```

Change the origin default in the same file to `allowed-origins: ${GATEWAY_ALLOWED_ORIGINS:http://localhost:5173,http://localhost:5174}`, in `docker-compose.yml` to `GATEWAY_ALLOWED_ORIGINS: ${GATEWAY_ALLOWED_ORIGINS:-http://localhost:5173,http://localhost:5174}`, and in `.env.example` to `# GATEWAY_ALLOWED_ORIGINS=http://localhost:5173,http://localhost:5174  # comma-separated origins of the site and the admin console (CORS and WebSocket)`.

- [ ] **Step 4: Sign-out redirect.** In `tools/keycloak/seed-dev-users.sh`, before the last `echo`:

```bash
admin_id="$(kcadm get clients -r seatflow -q clientId=seatflow-admin --fields id --format csv --noquotes | tr -d '\r')"
kcadm update "clients/$admin_id" -r seatflow -s 'attributes."post.logout.redirect.uris"=+' \
  -s baseUrl=http://localhost:5174/admin/ >/dev/null
```

- [ ] **Step 5:** Run `mvn -B -q -pl services/gateway -am verify` (PASS) and `bash -n tools/keycloak/seed-dev-users.sh`.

- [ ] **Step 6: Commit** `feat(gateway): route the admin APIs and allow the console's origin` (the five files by pathspec).

---

### Task 2: Console shell, sign-in and audit search (first screen)

**Files:**
- Create: `web/site/vite.admin.config.ts`, `web/site/admin/index.html`, `web/site/admin/src/{main.tsx,admin.css,auth.tsx,Layout.tsx,useApi.ts}`, `web/site/admin/src/lib/{claims.ts,audit.ts,words.ts}`, `web/site/admin/src/pages/SearchPage.tsx`
- Modify: `web/site/package.json` (scripts), `web/site/tsconfig.json`, `web/site/vite.config.ts`, `web/site/eslint.config.js`, `.gitignore`, `Makefile`
- Delete: the empty `web/admin` placeholder
- Test: `web/site/admin/src/lib/claims.test.ts`, `audit.test.ts`, `web/site/admin/src/separate.test.ts`

**Interfaces:**
- Consumes: `request`, `ApiError` from `../../src/api/http`; `accessToken`, `completeSignIn` from `../../src/auth/session`; `signOutGate` from `../../src/auth/signOut`; `Pills`, `Notice`, `Failed`, `ThemeSwitch`, `RollingNumber` from `../../src/components/`.
- Produces: `useAuth(): { user, ready, problem, signIn, signOut, token, confirmed }`, `useApi(): <T>(path, options?) => Promise<T>`, `claims(token)`, `needsLogin(token, nowSeconds)`, `AuditItem`, `bookingOf(item)`, `searchPath(filter, value, afterId?)`, `words(error)`, `takeDraft<T>(key)`, `dropDraft(key)`, `when(iso)`.

- [ ] **Step 1: Write the failing tests.**

`admin/src/lib/claims.test.ts`:

```ts
import { describe, expect, it } from "vitest";
import { claims, needsLogin } from "./claims";

const token = (body: object) => `h.${btoa(JSON.stringify(body)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "")}.s`;

describe("claims", () => {
  it("reads the roles and the sign-in time", () => {
    expect(claims(token({ realm_access: { roles: ["admin"] }, auth_time: 100 }))).toEqual({ roles: ["admin"], authTime: 100 });
  });
  it("reads nothing from what is not a token", () => {
    expect(claims("garbage")).toEqual({ roles: [], authTime: null });
    expect(claims(null)).toEqual({ roles: [], authTime: null });
  });
  it("asks to sign in again after four minutes, or when the time is unknown", () => {
    expect(needsLogin(token({ auth_time: 1000 }), 1240)).toBe(false);
    expect(needsLogin(token({ auth_time: 1000 }), 1241)).toBe(true);
    expect(needsLogin(token({}), 1000)).toBe(true);
  });
});
```

`admin/src/lib/audit.test.ts`:

```ts
import { describe, expect, it } from "vitest";
import { type AuditItem, bookingOf, searchPath } from "./audit";

const item = (more: Partial<AuditItem>) => ({ producer: "seat-service", aggregateId: "show-1", ...more }) as AuditItem;

describe("audit", () => {
  it("builds the search address, with a page only when asked", () => {
    expect(searchPath("showId", "s1")).toBe("/admin/v1/audit/events?showId=s1");
    expect(searchPath("showId", "s1", 42)).toBe("/admin/v1/audit/events?showId=s1&afterId=42");
  });
  it("finds the booking a row is about", () => {
    expect(bookingOf(item({ payload: { bookingId: "b1" } }))).toBe("b1");
    expect(bookingOf(item({ producer: "booking-service", aggregateId: "b2" }))).toBe("b2");
    expect(bookingOf(item({}))).toBeNull();
  });
});
```

`admin/src/separate.test.ts`:

```ts
import { expect, it } from "vitest";

const site = import.meta.glob<string>("../../src/**/*.{ts,tsx}", { query: "?raw", import: "default", eager: true });

it("the site neither links to the console nor imports it", () => {
  expect(Object.keys(site).length).toBeGreaterThan(20);
  expect(Object.entries(site).filter(([, code]) => code.includes("/admin") || code.includes("seatflow-admin")).map(([file]) => file)).toEqual([]);
});
```

- [ ] **Step 2: Wire the second build.**

`web/site/vite.admin.config.ts`:

```ts
import react from "@vitejs/plugin-react";
import { fileURLToPath } from "node:url";
import { defineConfig } from "vite";

const here = (path: string) => fileURLToPath(new URL(path, import.meta.url));

/* The hidden console: its own entry and its own output, the site's dependencies and design. */
export default defineConfig({
  root: here("./admin"),
  envDir: here("."),
  base: "/admin/",
  plugins: [react()],
  server: { port: 5174, strictPort: true, fs: { allow: [here(".")] } },
  preview: { port: 5174, strictPort: true },
  build: { outDir: here("./dist-admin"), emptyOutDir: true },
});
```

- `package.json` scripts: add `"dev:admin": "vite --config vite.admin.config.ts"`, change `"build"` to `"vite build && vite build --config vite.admin.config.ts"`.
- `vite.config.ts`: `test: { include: ["src/**/*.test.{ts,tsx}", "admin/src/**/*.test.{ts,tsx}"] }`.
- `tsconfig.json` include: add `"admin/src"` and `"vite.admin.config.ts"`.
- `eslint.config.js`: `globalIgnores(["dist", "dist-admin", "playwright-report", "test-results"])`.
- `.gitignore`: add `web/site/dist-admin/`.
- `Makefile`: add `admin-dev` to `WEB_TARGETS` and `.PHONY`, and:

```make
admin-dev: ## run the admin console on http://localhost:5174/admin/
> mkdir -p "$(DEV_CACHE)/tmp"
> cd web/site && npm ci && npm run dev:admin
```

CI needs no change: the `web` job's lint, typecheck, test and build now cover the console.

Run `cd web/site && npm test`. Expected: `claims` and `audit` tests FAIL (modules missing), `separate` passes.

- [ ] **Step 3: The pure modules.**

`admin/src/lib/claims.ts`:

```ts
/* Read for the screen only: every service verifies the token and the role itself. */
export interface Claims { roles: string[]; authTime: number | null }

export function claims(token: string | null): Claims {
  try {
    const body = JSON.parse(atob(token!.split(".")[1].replace(/-/g, "+").replace(/_/g, "/")));
    return { roles: body.realm_access?.roles ?? [], authTime: typeof body.auth_time === "number" ? body.auth_time : null };
  } catch {
    return { roles: [], authTime: null };
  }
}

/** The services refuse a sensitive action 5 minutes after sign-in; ask one minute earlier. */
export function needsLogin(token: string | null, nowSeconds: number): boolean {
  const at = claims(token).authTime;
  return at === null || nowSeconds - at > 240;
}
```

`admin/src/lib/audit.ts`:

```ts
export interface AuditItem {
  id: number; producer: string; aggregateId: string; kind: string; aggregateSeq: number; aggregateSeqTo: number;
  type: string; occurredAt: string; actor?: { id: string; role: string }; correlationId?: string;
  payload?: Record<string, unknown>; links?: { trace: string; logs: string };
}

export const FILTERS = [
  { value: "bookingId", label: "Booking" }, { value: "showId", label: "Show" },
  { value: "userId", label: "Customer" }, { value: "correlationId", label: "Request" },
] as const;
export type Filter = (typeof FILTERS)[number]["value"];

/** What Audit accepts as a filter value. */
export const ID = /^[A-Za-z0-9._-]{1,128}$/;

export function searchPath(filter: Filter, value: string, afterId?: number): string {
  const query = new URLSearchParams({ [filter]: value });
  if (afterId) query.set("afterId", String(afterId));
  return `/admin/v1/audit/events?${query}`;
}

export function bookingOf(item: AuditItem): string | null {
  const id = item.payload?.bookingId;
  if (typeof id === "string") return id;
  return item.producer === "booking-service" ? item.aggregateId : null;
}

const clock = new Intl.DateTimeFormat("en-IN", { timeZone: "Asia/Kolkata", day: "numeric", month: "short", hour: "2-digit", minute: "2-digit", second: "2-digit" });
export const when = (iso: string) => clock.format(new Date(iso));
```

`admin/src/lib/words.ts`:

```ts
import { ApiError } from "../../../src/api/http";

const WORDS: Record<string, string> = {
  FORBIDDEN: "This account is not allowed to do that.",
  REAUTH_REQUIRED: "Confirm it is you, then try again.",
  BAD_FILTER: "Use letters, digits, dots, dashes and underscores only.",
  AUDIT_UNAVAILABLE: "The search could not be recorded, so nothing is shown. Try again.",
  NOT_ESCALATED: "This refund no longer needs a retry.",
  INVALID_SLABS: "Those rules are not allowed. Each row must start later and refund no less than the row under it.",
  SCREEN_BUSY: "That screen has a show within three hours of this time.",
  START_OUT_OF_RANGE: "Pick a time after the booking cutoff and within 60 days.",
  INVALID_PRICES: "Give a price between ₹1 and ₹100,000 for every tier.",
  TOO_MANY_REQUESTS: "Too many requests. Wait a moment.",
  UNREACHABLE: "Nothing answered. Try again in a moment.",
};

export const words = (error: unknown) =>
  (error instanceof ApiError && WORDS[error.code]) || "That did not work. Try again.";
```

Run `npm test`. Expected: PASS.

- [ ] **Step 4: Sign-in, layout and entry.**

`admin/index.html`: copy `web/site/index.html` (same theme script, favicon and `<div id="root">`), set `<title>SeatFlow admin</title>`, add `<meta name="robots" content="noindex" />`.

`admin/src/auth.tsx`:

```tsx
import { UserManager } from "oidc-client-ts";
import { createContext, type ReactNode, useContext, useEffect, useMemo, useState } from "react";
import { useLocation } from "react-router";
import { accessToken, type SessionUser, userName } from "../../src/auth/session";
import { signOutGate } from "../../src/auth/signOut";
import { Notice } from "../../src/components/State";
import { claims, needsLogin } from "./lib/claims";

const AUTHORITY = import.meta.env.VITE_KEYCLOAK_AUTHORITY ?? "http://localhost:8080/realms/seatflow";

/* Keeps its session in sessionStorage (the library's default): closing the tab ends it. */
export const manager = new UserManager({
  authority: AUTHORITY,
  client_id: "seatflow-admin",
  redirect_uri: `${location.origin}/admin/auth/callback`,
  post_logout_redirect_uri: `${location.origin}/admin/`,
  response_type: "code",
  scope: "openid profile",
  automaticSilentRenew: false,
});
const gate = signOutGate(manager, () => location.assign("/admin/"));

interface Auth {
  user: { name: string; admin: boolean } | null;
  ready: boolean;
  problem: string | null;
  signIn(returnTo: string): void;
  signOut(): void;
  token(): Promise<string | null>;
  /** True when the sign-in is recent enough for a sensitive action; else saves the draft and asks Keycloak again. */
  confirmed(returnTo: string, draftKey: string, draft: object): Promise<boolean>;
}

const AuthContext = createContext<Auth | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const [session, setSession] = useState<{ user: SessionUser | null; ready: boolean }>({ user: null, ready: false });
  const [problem, setProblem] = useState<string | null>(null);

  useEffect(() => {
    let live = true;
    const loaded = (user: SessionUser) => setSession({ user, ready: true });
    const unloaded = () => setSession({ user: null, ready: true });
    manager.events.addUserLoaded(loaded);
    manager.events.addUserUnloaded(unloaded);
    void accessToken(manager)
      .then(() => manager.getUser())
      .catch(() => null)
      .then((user) => { if (live) setSession((now) => (now.ready ? now : { user, ready: true })); });
    return () => {
      live = false;
      manager.events.removeUserLoaded(loaded);
      manager.events.removeUserUnloaded(unloaded);
    };
  }, []);

  const actions = useMemo(() => {
    const redirect = (args: { state: string; prompt?: string }) => {
      setProblem(null);
      manager.signinRedirect(args).catch(() => setProblem("Sign in is not reachable right now."));
    };
    return {
      signIn: (returnTo: string) => gate.signIn(() => redirect({ state: returnTo })),
      signOut: gate.signOut,
      token: () => accessToken(manager),
      confirmed: async (returnTo: string, draftKey: string, draft: object) => {
        if (!needsLogin(await accessToken(manager), Date.now() / 1000)) return true;
        sessionStorage.setItem(draftKey, JSON.stringify(draft));
        redirect({ state: returnTo, prompt: "login" });
        return false;
      },
    };
  }, []);

  const user = session.user
    ? { name: userName(session.user.profile), admin: claims(session.user.access_token).roles.includes("admin") }
    : null;
  return <AuthContext value={{ user, ready: session.ready, problem, ...actions }}>{children}</AuthContext>;
}

export function useAuth(): Auth {
  const auth = useContext(AuthContext);
  if (!auth) throw new Error("useAuth needs an AuthProvider");
  return auth;
}

/** A form kept across a repeat sign-in. Read in a state initialiser, dropped in an effect. */
export function takeDraft<T>(key: string): T | null {
  try {
    return JSON.parse(sessionStorage.getItem(key) ?? "null") as T | null;
  } catch {
    return null;
  }
}
export const dropDraft = (key: string) => sessionStorage.removeItem(key);

/** Shows the console to an admin only. Cosmetic: the services are what refuse. */
export function RequireAdmin({ children }: { children: ReactNode }): ReactNode {
  const { user, ready, problem, signIn, signOut } = useAuth();
  const { pathname } = useLocation();
  useEffect(() => {
    if (ready && !user) signIn(pathname);
  }, [ready, user, signIn, pathname]);
  if (user?.admin) return children;
  if (user) {
    return (
      <main className="notice-page">
        <Notice title="This account cannot use the console"
          action={<button type="button" className="button" onClick={signOut}>Sign out</button>} />
      </main>
    );
  }
  return (
    <main className="missing">
      <h1>{problem ?? "Taking you to sign in"}</h1>
      {problem && <p><button type="button" className="button" onClick={() => signIn(pathname)}>Try again</button></p>}
    </main>
  );
}
```

`admin/src/useApi.ts`:

```ts
import { useCallback } from "react";
import { request, type RequestOptions } from "../../src/api/http";
import { useAuth } from "./auth";

export function useApi() {
  const { token } = useAuth();
  return useCallback(
    async <T,>(path: string, options: RequestOptions = {}) => request<T>(path, { ...options, token: await token() }),
    [token],
  );
}
```

`admin/src/Layout.tsx` (the site's header classes and nav pill):

```tsx
import { motion } from "motion/react";
import { useState } from "react";
import { Link, Outlet, ScrollRestoration } from "react-router";
import "../../src/app/Layout.css";
import { ThemeSwitch } from "../../src/components/ThemeSwitch";
import { RequireAdmin, useAuth } from "./auth";

const LINKS = [{ name: "Search", to: "/" }, { name: "Refunds", to: "/refunds" }, { name: "Policy", to: "/policy" }, { name: "Shows", to: "/shows" }];

export function Layout() {
  const [over, setOver] = useState<string | null>(null);
  const { user, signOut } = useAuth();
  return (
    <>
      <header className="nav">
        <Link to="/" viewTransition className="wordmark">
          <span className="mark" aria-hidden="true"><i /><i /><i /></span>
          SeatFlow admin
        </Link>
        <nav onPointerLeave={() => setOver(null)}>
          {LINKS.map(({ name, to }) => (
            <span key={name} className="navlink" onPointerEnter={() => setOver(name)}>
              {over === name && (
                <motion.span layoutId="navpill" className="navpill" transition={{ type: "spring", stiffness: 420, damping: 30 }} />
              )}
              <Link to={to} viewTransition>{name}</Link>
            </span>
          ))}
        </nav>
        <ThemeSwitch />
        <div className="account">
          {user && (
            <>
              <span className="who">{user.name}</span>
              <button type="button" className="button quiet small" onClick={signOut}>Sign out</button>
            </>
          )}
        </div>
      </header>
      <RequireAdmin><Outlet /></RequireAdmin>
      <ScrollRestoration />
    </>
  );
}
```

`admin/src/main.tsx` (later tasks add their route here):

```tsx
import "@fontsource-variable/bricolage-grotesque/standard.css";
import "@fontsource-variable/schibsted-grotesk";
import "../../src/styles/tokens.css";
import "../../src/styles/base.css";
import "./admin.css";
import { MotionConfig } from "motion/react";
import { StrictMode, useEffect } from "react";
import { createRoot } from "react-dom/client";
import { createBrowserRouter, useNavigate } from "react-router";
import { RouterProvider } from "react-router/dom";
import { completeSignIn } from "../../src/auth/session";
import { AuthProvider, manager } from "./auth";
import { Layout } from "./Layout";
import { SearchPage } from "./pages/SearchPage";

function Callback() {
  const navigate = useNavigate();
  useEffect(() => {
    completeSignIn(manager).then(
      (path) => void navigate(path, { replace: true }),
      () => void navigate("/", { replace: true }),
    );
  }, [navigate]);
  return <main className="loading" role="status" aria-label="Signing you in"><i /><i /><i /></main>;
}

const router = createBrowserRouter(
  [
    { path: "/auth/callback", element: <Callback /> },
    { element: <Layout />, children: [{ path: "/", element: <SearchPage /> }] },
  ],
  { basename: "/admin" },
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
```

`admin/src/admin.css`:

```css
.admin { min-height: 70dvh; max-width: 1280px; margin: 0 auto; padding: 32px 32px 80px; }
.admin h1 { font-size: 72px; font-weight: 800; font-stretch: 80%; }
.admin-bar { display: flex; align-items: center; gap: 14px; margin-bottom: 28px; flex-wrap: wrap; }
.admin input, .admin select { padding: 12px 16px; border: 2px solid color-mix(in srgb, var(--ink) 22%, transparent); border-radius: 12px; background: var(--raised); color: var(--ink); font: 600 16px var(--font-body); }
.admin-bar input[type="search"] { flex: 1; min-width: 360px; }
.admin table { width: 100%; border-collapse: collapse; text-align: left; }
.admin th { padding: 0 16px 10px 0; border-bottom: 2px solid var(--ink); font-size: 14px; }
.admin td { padding: 14px 16px 14px 0; border-bottom: 2px dashed color-mix(in srgb, var(--muted) 28%, transparent); vertical-align: top; }
.admin td a, .admin summary { color: var(--ink); font-weight: 700; text-underline-offset: 4px; }
.admin pre { max-width: 60ch; margin: 8px 0 0; padding: 14px; overflow: auto; background: var(--sunk); border-radius: 20px 6px; font-size: 13px; }
.admin-panel { padding: 32px 36px; background: var(--sunk); border-radius: var(--r-panel); }
.admin-form { display: grid; grid-template-columns: 200px 1fr; gap: 14px 20px; align-items: center; max-width: 720px; }
.admin-gap td { background: var(--tomato); color: var(--on-accent); }
.admin-note { color: var(--muted); }
.admin-problem { color: var(--tomato-text); font-weight: 650; }
```

- [ ] **Step 5: The search screen.** `admin/src/pages/SearchPage.tsx`:

```tsx
import { type FormEvent, useState } from "react";
import { Link } from "react-router";
import { Pills } from "../../../src/components/Pills";
import { RollingNumber } from "../../../src/components/RollingNumber";
import { Notice } from "../../../src/components/State";
import { type AuditItem, bookingOf, type Filter, FILTERS, ID, searchPath, when } from "../lib/audit";
import { words } from "../lib/words";
import { useApi } from "../useApi";

interface Answer { items: AuditItem[]; nextAfterId?: number }
interface Search { filter: Filter; value: string; items: AuditItem[] | null; next?: number }

/* Kept in memory so that coming back from a trace shows the list; a customer id never reaches the address or storage. */
let last: Search = { filter: "bookingId", value: "", items: null };

export function SearchPage() {
  const api = useApi();
  const [search, setSearch] = useState<Search>(last);
  const [problem, setProblem] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const show = (next: Search) => { last = next; setSearch(next); };

  async function run(afterId?: number) {
    const value = search.value.trim();
    if (!ID.test(value)) return setProblem("Use letters, digits, dots, dashes and underscores only.");
    setBusy(true);
    setProblem(null);
    try {
      const answer = await api<Answer>(searchPath(search.filter, value, afterId));
      const items = afterId ? [...(search.items ?? []), ...answer.items] : answer.items;
      show({ ...search, value, items, next: answer.nextAfterId });
    } catch (error) {
      setProblem(words(error));
    } finally {
      setBusy(false);
    }
  }
  const submit = (e: FormEvent) => { e.preventDefault(); void run(); };

  return (
    <main className="admin">
      <h1>Audit search</h1>
      <form className="admin-bar" onSubmit={submit}>
        <Pills label="Search by" id="audit-filter" options={FILTERS} value={search.filter}
          onChange={(filter) => show({ filter: filter as Filter, value: "", items: null })} />
        <input type="search" aria-label="Id" placeholder="Paste an id" value={search.value}
          onChange={(e) => show({ ...search, value: e.target.value })} />
        <button type="submit" className="button" disabled={busy}>Search</button>
      </form>
      {problem && <p className="admin-problem" role="alert">{problem}</p>}
      {search.items?.length === 0 && <Notice title="Nothing recorded">Check the id and what you searched by.</Notice>}
      {!!search.items?.length && (
        <>
          <p className="admin-note"><RollingNumber text={String(search.items.length)} /> rows, oldest first. Your searches are recorded too.</p>
          <table>
            <thead><tr><th>When</th><th>What</th><th>From</th><th>Who</th><th>Booking</th></tr></thead>
            <tbody>
              {search.items.map((item) => {
                const booking = bookingOf(item);
                return (
                  <tr key={item.id} className={item.kind === "GAP" ? "admin-gap" : undefined}>
                    <td className="num">{when(item.occurredAt)}</td>
                    <td><details><summary>{item.type}</summary><pre>{JSON.stringify(item.payload ?? {}, null, 2)}</pre></details></td>
                    <td>{item.producer}</td>
                    <td>{item.actor ? `${item.actor.role} ${item.actor.id}` : ""}</td>
                    <td>{booking && <Link to={`/bookings/${booking}`} viewTransition>Trace</Link>}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
          {search.next && <p><button type="button" className="button quiet" disabled={busy} onClick={() => void run(search.next)}>Load more</button></p>}
        </>
      )}
    </main>
  );
}
```

- [ ] **Step 6:** Run `make web-check`. Expected: lint, typecheck, tests and both builds PASS; `web/site/dist-admin/index.html` exists and `web/site/dist` holds no `seatflow-admin` string.

- [ ] **Step 7: Commit** `feat(admin): console shell, sign-in and audit search`.

- [ ] **Step 8: Show the first screen, then continue.** With the stack up (`make up`), run `make admin-dev`, sign in at `http://localhost:5174/admin/` as `admin1` (the owner types the password), search a show id, take a screenshot and show it to the owner in chat. Continue with Task 3 without waiting; apply any comment on the look when it arrives.

---

### Task 3: Booking trace

**Files:**
- Create: `web/site/admin/src/pages/TracePage.tsx`
- Modify: `web/site/admin/src/main.tsx` (route `{ path: "/bookings/:bookingId", element: <TracePage /> }`)

**Interfaces:**
- Consumes: `AuditItem`, `when`, `useApi`, `words`.
- Produces: route `/bookings/:bookingId`.

The endpoint (`GET /admin/v1/audit/bookings/{id}/timeline`, `{bookingId, items}`, at most 500, ordered by time) is built and tested; this task is the screen.

- [ ] **Step 1: The page.**

```tsx
import { useEffect, useState } from "react";
import { Link, useParams } from "react-router";
import { Failed, Notice } from "../../../src/components/State";
import { type AuditItem, when } from "../lib/audit";
import { words } from "../lib/words";
import { useApi } from "../useApi";

function Trace({ bookingId }: { bookingId: string }) {
  const api = useApi();
  const [items, setItems] = useState<AuditItem[] | null>(null);
  const [problem, setProblem] = useState<string | null>(null);
  const [round, setRound] = useState(0);

  useEffect(() => {
    let live = true;
    api<{ items: AuditItem[] }>(`/admin/v1/audit/bookings/${encodeURIComponent(bookingId)}/timeline`).then(
      (answer) => { if (live) setItems(answer.items); },
      (error) => { if (live) setProblem(words(error)); },
    );
    return () => { live = false; };
  }, [api, bookingId, round]);

  if (problem) return <Failed what="The trace" onRetry={() => { setProblem(null); setRound(round + 1); }} />;
  if (!items) return <p className="admin-note" role="status">Loading the trace.</p>;
  if (items.length === 0) return <Notice title="Nothing recorded">No event names this booking.</Notice>;
  return (
    <>
      {items.length === 500 && <p className="admin-problem">Only the first 500 rows are shown.</p>}
      <table>
        <thead><tr><th>When</th><th>What</th><th>From</th><th>Who</th><th>Follow</th></tr></thead>
        <tbody>
          {items.map((item) => (
            <tr key={item.id} className={item.kind === "GAP" ? "admin-gap" : undefined}>
              <td className="num">{when(item.occurredAt)}</td>
              <td>
                <details>
                  <summary>{item.kind === "GAP" ? `Missing events ${item.aggregateSeq} to ${item.aggregateSeqTo}` : item.type}</summary>
                  <pre>{JSON.stringify(item.payload ?? {}, null, 2)}</pre>
                </details>
              </td>
              <td>{item.producer}</td>
              <td>{item.actor ? `${item.actor.role} ${item.actor.id}` : ""}</td>
              <td>
                {item.links && (
                  <>
                    <a href={item.links.trace} target="_blank" rel="noreferrer">Trace</a>{" "}
                    <a href={item.links.logs} target="_blank" rel="noreferrer">Logs</a>
                  </>
                )}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </>
  );
}

export function TracePage() {
  const { bookingId = "" } = useParams();
  return (
    <main className="admin">
      <Link to="/" viewTransition className="back">Back to search</Link>
      <h1>Booking trace</h1>
      <p className="admin-note num">{bookingId}</p>
      {/* keyed, so one booking never shows another's rows */}
      <Trace key={bookingId} bookingId={bookingId} />
    </main>
  );
}
```

- [ ] **Step 2:** Add the route, run `make web-check` (PASS). With `make up` (or `make up-obs` for the Trace and Logs links) open one booking from a search.

- [ ] **Step 3: Commit** `feat(admin): booking trace screen`.

---

### Task 4: Escalated refunds, with audited reads and a recent sign-in

**Files:**
- Create: `libs/events/schema/payloads/admin.admin-viewed.v1.json`, `libs/events/fixtures/payloads/valid/AdminViewed.json`, `libs/events/fixtures/payloads/invalid/{AdminViewed.missing-required.json,AdminViewed.pii.json}`
- Modify: `libs/events/payload.go`, `libs/events/java/src/main/java/dev/seatflow/events/PayloadValidator.java`, `libs/events/contract_test.go` (add `"AdminViewed"` to `newContractTypes`)
- Modify: `libs/platform/java/src/main/java/dev/seatflow/platform/admin/{AdminAudit,AdminGuard}.java`
- Create: `libs/platform/java/src/main/java/dev/seatflow/platform/admin/RecentLogin.java`
- Modify: `services/payment/src/main/java/dev/seatflow/payment/api/AdminController.java`, `services/payment/src/test/java/dev/seatflow/payment/testsupport/PaymentStack.java`
- Create: `web/site/admin/src/pages/RefundsPage.tsx`; modify `admin/src/main.tsx`
- Test: `libs/platform/java/src/test/java/dev/seatflow/platform/admin/RecentLoginTest.java`, `services/payment/src/test/java/dev/seatflow/payment/AdminReadIT.java`

**Interfaces:**
- Produces: `AdminGuard.viewed(Authentication auth, String action, String targetId)`; `RecentLogin.require(Authentication auth)` throwing `ApiException(403, "REAUTH_REQUIRED")`; `GET /admin/v1/refunds/escalated` answering `{"items":[{"refundId","paymentId","bookingId","reason","escalatedAt","amountPaise","reservedPaise"}]}` (at most 100).

- [ ] **Step 1: The event type.** `admin.admin-viewed.v1.json`:

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "$id": "https://seatflow.dev/schemas/payloads/admin.admin-viewed.v1.json",
  "title": "AdminViewed payload v1 (admin.actions; open to added fields, card data and PII forbidden by name)",
  "type": "object",
  "additionalProperties": true,
  "required": ["action", "targetId"],
  "properties": {
    "action": { "type": "string", "minLength": 1, "maxLength": 2048 },
    "targetId": { "type": "string", "minLength": 1, "maxLength": 2048 },
    "cardNumber": false, "pan": false, "cvv": false, "cvc": false, "cardToken": false,
    "email": false, "name": false, "contactEmail": false, "contactName": false, "token": false
  }
}
```

Fixtures: valid `{"action":"ListEscalatedRefunds","targetId":"escalated-refunds"}`; missing-required `{"action":"ListEscalatedRefunds"}`; pii `{"action":"ListEscalatedRefunds","targetId":"escalated-refunds","email":"a@b.test"}`. Register in `payload.go` (`"AdminViewed": "admin.admin-viewed.v1.json",`) and `PayloadValidator.java` (`entry("AdminViewed", "admin.admin-viewed.v1.json")`).

Run `cd libs/events && go test ./...` and `make schema-compat`. Expected: PASS.

- [ ] **Step 2: Write the failing tests.**

`RecentLoginTest.java`:

```java
package dev.seatflow.platform.admin;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class RecentLoginTest {

    private static JwtAuthenticationToken signedIn(Long authTime) {
        Jwt.Builder jwt = Jwt.withTokenValue("t").header("alg", "RS256").subject("admin");
        if (authTime != null) {
            jwt.claim("auth_time", authTime);
        }
        return new JwtAuthenticationToken(jwt.build());
    }

    @Test
    void aSignInOfTheLastFiveMinutesPasses() {
        assertThatCode(() -> RecentLogin.require(signedIn(Instant.now().getEpochSecond() - 200)))
                .doesNotThrowAnyException();
    }

    @Test
    void anOlderOrUnknownSignInIsRefused() {
        for (Long at : new Long[] {Instant.now().getEpochSecond() - 301, null}) {
            assertThatThrownBy(() -> RecentLogin.require(signedIn(at))).isInstanceOf(ApiException.class)
                    .hasMessage("REAUTH_REQUIRED");
        }
    }
}
```

`AdminReadIT.java`:

```java
package dev.seatflow.payment;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.payment.testsupport.PaymentStack;
import dev.seatflow.payment.testsupport.RefundRig;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class AdminReadIT {

    private static final String PATH = "/admin/v1/refunds/escalated";
    private static RefundRig r;

    @BeforeAll
    static void start() throws Exception {
        r = new RefundRig();
    }

    @AfterAll
    static void stop() {
        r.close();
    }

    private int viewed() {
        return r.jdbc.queryForObject("SELECT count(*) FROM outbox WHERE body->>'type' = 'AdminViewed'", Integer.class);
    }

    @Test
    void anAdminSeesEscalatedRefundsAndTheReadIsRecorded() throws Exception {
        r.park();
        UUID b = r.booking(45000);
        UUID id = r.refund(b, 75);
        r.jdbc.update("UPDATE refund SET status = 'FAILED_ESCALATED', escalation_reason = 'X', "
                + "escalated_at = now() WHERE booking_id = ?", b);
        int before = viewed();

        var reply = PaymentStack.call(r.w.app, "GET", PATH, PaymentStack.token("seatflow-admin", "admin"), null, null);

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).contains(id.toString()).contains("\"reason\":\"X\"").doesNotContain("tok_");
        assertThat(viewed()).isEqualTo(before + 1);
    }

    @Test
    void anyoneElseIsRefusedAndNothingIsRecordedAsViewed() throws Exception {
        int before = viewed();
        assertThat(PaymentStack.call(r.w.app, "GET", PATH, PaymentStack.token("seatflow-support", "support"), null,
                null).status()).isEqualTo(403);
        assertThat(viewed()).isEqualTo(before);
    }
}
```

Run `mvn -B verify -pl services/payment -am`. Expected: compile failure (`RecentLogin` missing), then `AdminReadIT` 404.

- [ ] **Step 3: Platform.** `RecentLogin.java`:

```java
package dev.seatflow.platform.admin;

import java.time.Duration;
import java.time.Instant;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * A sensitive admin action needs a sign-in of the last five minutes ({@code auth_time}; a refreshed token keeps the
 * time of the sign-in). Call it inside {@link AdminGuard#run}, so a refusal is audited.
 */
public final class RecentLogin {

    private static final Duration MAX_AGE = Duration.ofMinutes(5);

    private RecentLogin() {}

    public static void require(Authentication auth) {
        if (auth instanceof JwtAuthenticationToken token
                && token.getToken().getClaim("auth_time") instanceof Number at
                && Instant.ofEpochSecond(at.longValue()).isAfter(Instant.now().minus(MAX_AGE))) {
            return;
        }
        throw new ApiException(403, "REAUTH_REQUIRED");
    }
}
```

In `AdminAudit`:

```java
    void viewed(Actor actor, String action, String targetId) {
        String payload = JSON.createObjectNode().put("action", cut(action)).put("targetId", cut(targetId)).toString();
        String target = cut(targetId);
        transaction.executeWithoutResult(status ->
                outbox.add(new EventDraft("AdminViewed", target, actor, null, payload), TOPIC, target));
    }
```

In `AdminGuard`:

```java
    /**
     * Records that an admin read data ({@code AdminViewed}). Call it before returning the data: if it cannot be
     * written this throws and nothing is returned.
     */
    public void viewed(Authentication auth, String action, String targetId) {
        audit.viewed(actor(auth), action, targetId);
    }
```

- [ ] **Step 4: Payment.** In `PaymentStack.token` add `.claim("auth_time", Instant.now().getEpochSecond())` to the claims builder, so the existing admin tests keep passing. In `AdminController` inject `RefundStore refunds`, add:

```java
    public record EscalatedList(java.util.List<RefundStore.Escalated> items) {
    }

    @GetMapping("/refunds/escalated")
    public EscalatedList escalated(Authentication auth) {
        return guard.run(auth, "ListEscalatedRefunds", "escalated-refunds", null, () -> {
            EscalatedList list = new EscalatedList(refunds.escalated(100));
            guard.viewed(auth, "ListEscalatedRefunds", "escalated-refunds");
            return list;
        });
    }
```

and change the two retry suppliers to check the sign-in first:

```java
                () -> {
                    RecentLogin.require(auth);
                    return actions.retryRefund(auth.getName(), key, id, body);
                }));
```

(the same shape for `retryVoid`). Add one case to `AdminAuditIT`: a token built without `auth_time` gets 403 `REAUTH_REQUIRED` and one `AdminActionFailed` (add `PaymentStack.staleToken(String azp, String... roles)`, the same builder with `auth_time` 600 seconds in the past).

Run `mvn -B verify -pl services/payment -am`. Expected: PASS.

- [ ] **Step 5: The screen.** `admin/src/pages/RefundsPage.tsx`:

```tsx
import { useEffect, useState } from "react";
import { Link } from "react-router";
import { Failed, Notice } from "../../../src/components/State";
import { formatPaise } from "../../../src/lib/money";
import { dropDraft, takeDraft, useAuth } from "../auth";
import { when } from "../lib/audit";
import { words } from "../lib/words";
import { useApi } from "../useApi";

interface Escalated { refundId: string; bookingId: string; reason: string | null; escalatedAt: string | null; amountPaise: number }
interface Chosen { refundId: string; reasonCode: string; key: string }

const REASONS = [{ code: "PROVIDER_FIXED", label: "The provider fixed it" }, { code: "CARD_ISSUE_FIXED", label: "Card issue resolved" }, { code: "OPERATOR_CHECKED", label: "Checked by hand" }];
const DRAFT = "seatflow.admin.retry";

export function RefundsPage() {
  const api = useApi();
  const { confirmed } = useAuth();
  const [items, setItems] = useState<Escalated[] | null>(null);
  const [failed, setFailed] = useState(false);
  const [round, setRound] = useState(0);
  const [chosen, setChosen] = useState<Chosen | null>(() => takeDraft<Chosen>(DRAFT));
  const [message, setMessage] = useState<string | null>(null);
  useEffect(() => dropDraft(DRAFT), []);

  useEffect(() => {
    let live = true;
    api<{ items: Escalated[] }>("/admin/v1/refunds/escalated").then(
      (answer) => { if (live) { setItems(answer.items); setFailed(false); } },
      () => { if (live) setFailed(true); },
    );
    return () => { live = false; };
  }, [api, round]);

  async function retry(draft: Chosen) {
    setMessage(null);
    if (!(await confirmed("/refunds", DRAFT, draft))) return;
    try {
      await api(`/admin/v1/refunds/${draft.refundId}/retry`, {
        method: "POST", body: { reasonCode: draft.reasonCode }, idempotencyKey: draft.key,
      });
      setChosen(null);
      setMessage("Retry started. The list updates when the provider answers.");
      setRound((n) => n + 1);
    } catch (error) {
      setMessage(words(error));
    }
  }

  return (
    <main className="admin">
      <h1>Stuck refunds</h1>
      {message && <p role="status">{message}</p>}
      {failed && <Failed what="The list" onRetry={() => setRound(round + 1)} />}
      {!failed && !items && <p className="admin-note" role="status">Loading the list.</p>}
      {items?.length === 0 && <Notice title="No refund needs a person" />}
      {!!items?.length && (
        <table>
          <thead><tr><th>Since</th><th>Booking</th><th>Amount</th><th>Why</th><th>Retry</th></tr></thead>
          <tbody>
            {items.map((item) => (
              <tr key={item.refundId}>
                <td className="num">{item.escalatedAt && when(item.escalatedAt)}</td>
                <td><Link to={`/bookings/${item.bookingId}`} viewTransition>{item.bookingId.slice(0, 8)}</Link></td>
                <td className="num">{formatPaise(item.amountPaise)}</td>
                <td>{item.reason}</td>
                <td>
                  {chosen?.refundId === item.refundId ? (
                    <span className="admin-bar">
                      <select aria-label="Reason" value={chosen.reasonCode}
                        onChange={(e) => setChosen({ ...chosen, reasonCode: e.target.value, key: crypto.randomUUID() })}>
                        {REASONS.map((r) => <option key={r.code} value={r.code}>{r.label}</option>)}
                      </select>
                      <button type="button" className="button small" onClick={() => void retry(chosen)}>Send retry</button>
                    </span>
                  ) : (
                    <button type="button" className="button quiet small"
                      onClick={() => setChosen({ refundId: item.refundId, reasonCode: REASONS[0].code, key: crypto.randomUUID() })}>
                      Retry
                    </button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </main>
  );
}
```

Add `{ path: "/refunds", element: <RefundsPage /> }` to the router.

- [ ] **Step 6: Check `auth_time` is really in Keycloak's tokens.** With `make up`, sign in to the console and confirm `needsLogin` does not prompt right after sign-in (no second redirect on the first Send retry or Publish). If the claim is missing, add to the `seatflow-admin` client, through `tools/keycloak/seed-dev-users.sh`, a protocol mapper `oidc-usersessionmodel-note-mapper` with `user.session.note=AUTH_TIME`, `claim.name=auth_time`, `jsonType.label=long`, `access.token.claim=true`. Report which was needed.

- [ ] **Step 7:** `make web-check`, `mvn -B verify`. Commit `feat(admin): stuck refunds, audited reads and a recent sign-in for retries`.

---

### Task 5: Refund policy

**Files:**
- Modify: `services/payment/src/main/java/dev/seatflow/payment/api/AdminController.java`, `AdminReadIT.java`
- Create: `web/site/admin/src/lib/policy.ts`, `policy.test.ts`, `admin/src/pages/PolicyPage.tsx`; modify `admin/src/main.tsx`

**Interfaces:**
- Consumes: `AdminGuard.viewed`, `RecentLogin.require`, `PolicyService.active()`, existing `POST /admin/v1/refund-policies` with `{"slabs":[{"minSeconds","inclusive","percent"}]}`.
- Produces: `GET /admin/v1/refund-policies/active` answering `{policyId, version, slabs}`; `toSlabs(rows: Row[]): Slab[] | null`, `toRows(slabs: Slab[]): Row[]`.

- [ ] **Step 1: Failing tests.** Add to `AdminReadIT`:

```java
    @Test
    void anAdminReadsTheActivePolicyAndTheReadIsRecorded() throws Exception {
        int before = viewed();
        var reply = PaymentStack.call(r.w.app, "GET", "/admin/v1/refund-policies/active",
                PaymentStack.token("seatflow-admin", "admin"), null, null);
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).contains("\"version\"").contains("172800");
        assertThat(viewed()).isEqualTo(before + 1);
    }
```

`admin/src/lib/policy.test.ts`:

```ts
import { describe, expect, it } from "vitest";
import { toRows, toSlabs } from "./policy";

const seeded = [
  { minSeconds: 172800, inclusive: false, percent: 90 },
  { minSeconds: 43200, inclusive: true, percent: 75 },
  { minSeconds: 14400, inclusive: true, percent: 50 },
];

describe("policy", () => {
  it("turns the stored slabs into hours and back", () => {
    expect(toRows(seeded)[0]).toEqual({ hours: "48", inclusive: false, percent: "90" });
    expect(toSlabs(toRows(seeded))).toEqual(seeded);
  });
  it("refuses what the service would refuse", () => {
    const row = (hours: string, percent: string) => ({ hours, percent, inclusive: true });
    expect(toSlabs([])).toBeNull();
    expect(toSlabs([row("4", "101")])).toBeNull();
    expect(toSlabs([row("4", "")])).toBeNull();
    expect(toSlabs([row("4", "50"), row("12", "75")])).toBeNull();
    expect(toSlabs([row("12", "50"), row("4", "75")])).toBeNull();
    expect(toSlabs([row("0", "10")])).toBeNull();
  });
});
```

- [ ] **Step 2: Payment.** Inject `PolicyService policies` into `AdminController` and add:

```java
    @GetMapping("/refund-policies/active")
    public PolicyService.Policy activePolicy(Authentication auth) {
        return guard.run(auth, "ViewRefundPolicy", "refund-policies", null, () -> {
            PolicyService.Policy policy = policies.active();
            guard.viewed(auth, "ViewRefundPolicy", "refund-policies");
            return policy;
        });
    }
```

and in `publishPolicy` call `RecentLogin.require(auth)` first in the supplier.

- [ ] **Step 3: `admin/src/lib/policy.ts`.** The same rules as `PolicyService.parseSlabs`; the service stays the authority.

```ts
export interface Slab { minSeconds: number; inclusive: boolean; percent: number }
export interface Row { hours: string; inclusive: boolean; percent: string }

export const toRows = (slabs: Slab[]): Row[] =>
  slabs.map((s) => ({ hours: String(s.minSeconds / 3600), inclusive: s.inclusive, percent: String(s.percent) }));

export function toSlabs(rows: Row[]): Slab[] | null {
  const slabs: Slab[] = [];
  for (const row of rows) {
    const minSeconds = Math.round(Number(row.hours) * 3600);
    const percent = Number(row.percent);
    const before = slabs.at(-1);
    if (row.hours.trim() === "" || row.percent.trim() === "" || !Number.isSafeInteger(minSeconds) || minSeconds < 0
      || !Number.isInteger(percent) || percent < 0 || percent > 100
      || (before && (minSeconds >= before.minSeconds || percent > before.percent))) return null;
    slabs.push({ minSeconds, inclusive: row.inclusive, percent });
  }
  const last = slabs.at(-1);
  return !last || slabs.length > 32 || (last.minSeconds === 0 && last.percent > 0) ? null : slabs;
}
```

- [ ] **Step 4: `admin/src/pages/PolicyPage.tsx`.**

```tsx
import { useEffect, useState } from "react";
import { Failed } from "../../../src/components/State";
import { dropDraft, takeDraft, useAuth } from "../auth";
import { type Row, type Slab, toRows, toSlabs } from "../lib/policy";
import { words } from "../lib/words";
import { useApi } from "../useApi";

interface Policy { version: number; slabs: Slab[] }
interface Draft { rows: Row[]; key: string }
const DRAFT = "seatflow.admin.policy";

export function PolicyPage() {
  const api = useApi();
  const { confirmed } = useAuth();
  const [policy, setPolicy] = useState<Policy | null>(null);
  const [failed, setFailed] = useState(false);
  const [round, setRound] = useState(0);
  const [draft, setDraft] = useState<Draft | null>(() => takeDraft<Draft>(DRAFT));
  const [message, setMessage] = useState<string | null>(null);
  useEffect(() => dropDraft(DRAFT), []);

  useEffect(() => {
    let live = true;
    api<Policy>("/admin/v1/refund-policies/active").then(
      (answer) => { if (live) { setPolicy(answer); setFailed(false); } },
      () => { if (live) setFailed(true); },
    );
    return () => { live = false; };
  }, [api, round]);

  if (failed) return <main className="admin"><Failed what="The policy" onRetry={() => setRound(round + 1)} /></main>;
  if (!policy) return <main className="admin"><p className="admin-note" role="status">Loading the policy.</p></main>;

  const rows = draft?.rows ?? toRows(policy.slabs);
  // a changed form is a new request, so it gets a new key
  const change = (next: Row[]) => setDraft({ rows: next, key: crypto.randomUUID() });
  const edit = (i: number, more: Partial<Row>) => change(rows.map((r, at) => (at === i ? { ...r, ...more } : r)));
  const slabs = toSlabs(rows);

  async function publish() {
    if (!draft || !slabs) return;
    setMessage(null);
    if (!(await confirmed("/policy", DRAFT, draft))) return;
    try {
      await api("/admin/v1/refund-policies", { method: "POST", body: { slabs }, idempotencyKey: draft.key });
      setDraft(null);
      setMessage("Published. Bookings already made keep the rules they were sold with.");
      setRound((n) => n + 1);
    } catch (error) {
      setMessage(words(error));
    }
  }

  return (
    <main className="admin">
      <h1>Refund rules</h1>
      <p className="admin-note">Version <span className="num">{policy.version}</span> is in force. Under the last row nothing is refunded.</p>
      {message && <p role="status">{message}</p>}
      <div className="admin-panel">
        <table>
          <thead><tr><th>Hours before the show</th><th>Exactly at that hour counts</th><th>Refund percent</th><th /></tr></thead>
          <tbody>
            {rows.map((row, i) => (
              <tr key={i}>
                <td><input inputMode="decimal" aria-label="Hours" value={row.hours} onChange={(e) => edit(i, { hours: e.target.value })} /></td>
                <td><input type="checkbox" aria-label="Exactly at that hour counts" checked={row.inclusive} onChange={(e) => edit(i, { inclusive: e.target.checked })} /></td>
                <td><input inputMode="numeric" aria-label="Refund percent" value={row.percent} onChange={(e) => edit(i, { percent: e.target.value })} /></td>
                <td><button type="button" className="button quiet small" onClick={() => change(rows.filter((_, at) => at !== i))}>Remove</button></td>
              </tr>
            ))}
          </tbody>
        </table>
        <p><button type="button" className="button quiet small" onClick={() => change([...rows, { hours: "", inclusive: true, percent: "" }])}>Add a row</button></p>
      </div>
      {draft && !slabs && <p className="admin-problem" role="alert">Each row must start later than the row under it and refund no less.</p>}
      <p><button type="button" className="button" disabled={!draft || !slabs} onClick={() => void publish()}>Publish new rules</button></p>
    </main>
  );
}
```

Add `{ path: "/policy", element: <PolicyPage /> }` to the router.

- [ ] **Step 5:** `make web-check`, `mvn -B verify -pl services/payment -am` (PASS). Commit `feat(admin): view and publish the refund rules`.

---

### Task 6: Add a show

**Files:**
- Create: `services/catalog/src/main/java/dev/seatflow/catalog/show/AdminShows.java`, `api/AdminShowController.java`
- Modify: `services/catalog/src/main/java/dev/seatflow/catalog/show/ShowSeeder.java` (skip overlapping slots), `services/catalog/src/test/java/dev/seatflow/catalog/TestIssuer.java`
- Create: `web/site/admin/src/lib/show.ts`, `show.test.ts`, `admin/src/pages/ShowsPage.tsx`; modify `admin/src/main.tsx`
- Test: `services/catalog/src/test/java/dev/seatflow/catalog/AdminShowIT.java`

**Interfaces:**
- Produces: `GET /admin/v1/catalog/screens` answering `[{screenId, screenName, venueName, city, timezone, tiers}]`; `POST /admin/v1/catalog/shows` with `Idempotency-Key` (a UUID, which becomes the `showId`) and `{movieId, screenId, startsAt, hot, prices:{TIER:paise}}`, answering 201 `{"showId"}`, the same on a repeat. Refusals: 400 `INVALID_REQUEST|IDEMPOTENCY_KEY_REQUIRED|INVALID_IDEMPOTENCY_KEY|INVALID_PRICES|START_OUT_OF_RANGE`, 404 `MOVIE_NOT_FOUND|SCREEN_NOT_FOUND`, 409 `SCREEN_BUSY|IDEMPOTENCY_KEY_REUSED`, 403 `REAUTH_REQUIRED`.
- Web: `zonedIso(local: string, zone: string): string`, `toPaise(rupees: string): number | null`.

- [ ] **Step 1: Failing test.** In Catalog's `TestIssuer.token` add `.claim("auth_time", Instant.now().getEpochSecond())`. Then `AdminShowIT.java`:

```java
package dev.seatflow.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import dev.seatflow.catalog.show.SeedPlan;
import dev.seatflow.catalog.show.VenueStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

class AdminShowIT {

    private static final UUID MOVIE = UUID.randomUUID();
    private static TestIssuer issuer;
    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void start() throws Exception {
        issuer = new TestIssuer();
        app = CatalogStack.startTrusting(issuer.arguments());
        jdbc = app.getBean(JdbcTemplate.class);
        app.getBean(VenueStore.class).ensure(SeedPlan.load());
        jdbc.update("INSERT INTO movie (movie_id, source, source_id, title, language) "
                + "VALUES (?, 'SAMPLE', 'admin-it', 'Admin IT', 'en')", MOVIE);
    }

    @AfterAll
    static void stop() {
        app.close();
        issuer.close();
    }

    private static HttpResponse<String> post(String role, String key, Instant startsAt) throws Exception {
        String body = "{\"movieId\":\"" + MOVIE + "\",\"screenId\":\"mum-lumen-1\",\"startsAt\":\"" + startsAt
                + "\",\"hot\":false,\"prices\":{\"PREMIUM\":35000,\"GOLD\":25000,\"SILVER\":15000}}";
        String port = app.getEnvironment().getProperty("local.server.port");
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/admin/v1/catalog/shows"))
                    .header("Authorization", "Bearer " + issuer.token(role, "seatflow-admin"))
                    .header("Idempotency-Key", key).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private static int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    @Test
    void anAdminAddsOneShowOnceAndSeatIsTold() throws Exception {
        String key = UUID.randomUUID().toString();
        Instant at = Instant.now().plus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);
        assertThat(post("admin", key, at).statusCode()).isEqualTo(201);
        assertThat(post("admin", key, at).statusCode()).isEqualTo(201);
        assertThat(count("SELECT count(*) FROM show WHERE show_id = ?::uuid", key)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM outbox WHERE body->>'type' = 'ShowUpserted' "
                + "AND body->'actor'->>'role' = 'admin' AND body->>'aggregateId' = ?", key)).isEqualTo(1);
        assertThat(post("admin", key, at.plus(1, ChronoUnit.DAYS)).body()).contains("IDEMPOTENCY_KEY_REUSED");
        assertThat(post("admin", UUID.randomUUID().toString(), at.plus(1, ChronoUnit.HOURS)).body())
                .contains("SCREEN_BUSY");
        assertThat(post("admin", UUID.randomUUID().toString(), Instant.now().minusSeconds(60)).body())
                .contains("START_OUT_OF_RANGE");
    }

    @Test
    void anyoneElseIsRefusedAndAudited() throws Exception {
        assertThat(post("customer", UUID.randomUUID().toString(), Instant.now().plus(9, ChronoUnit.DAYS))
                .statusCode()).isEqualTo(403);
        assertThat(count("SELECT count(*) FROM outbox WHERE body->>'type' = 'AdminActionDenied'")).isPositive();
    }
}
```

Run `mvn -B verify -pl services/catalog -am`. Expected: FAIL (404).

- [ ] **Step 2: `AdminShows.java`** (package `dev.seatflow.catalog.show`, so it reuses `ShowSeeder.payload` and `TOPIC`):

```java
package dev.seatflow.catalog.show;

import dev.seatflow.events.Actor;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.sql.Array;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** A show added by hand. Insert-only, like the seeded ones; the request's key is the show id. */
@Component
public class AdminShows {

    public record ScreenOption(String screenId, String screenName, String venueName, String city, String timezone,
            List<String> tiers) {}

    public record NewShow(UUID showId, UUID movieId, String screenId, Instant startsAt, boolean hot,
            Map<String, Long> prices) {}

    private static final long MAX_PRICE = 10_000_000;

    private final JdbcTemplate jdbc;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Duration cutoff = Duration.ofMinutes(SeedPlan.load().cutoffMinutes());

    public AdminShows(JdbcTemplate jdbc, OutboxWriter outbox, PlatformTransactionManager transactions, Clock clock) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    public List<ScreenOption> screens() {
        return jdbc.query("SELECT sc.screen_id, sc.name, v.name AS venue, v.city, v.timezone, "
                + "(SELECT array_agg(DISTINCT t.tier) FROM seat_template t WHERE t.screen_id = sc.screen_id) AS tiers "
                + "FROM screen sc JOIN venue v ON v.venue_id = sc.venue_id ORDER BY v.city, v.name, sc.name",
                (rs, n) -> {
                    Array tiers = rs.getArray("tiers");
                    return new ScreenOption(rs.getString("screen_id"), rs.getString("name"), rs.getString("venue"),
                            rs.getString("city"), rs.getString("timezone"),
                            tiers == null ? List.of() : List.of((String[]) tiers.getArray()));
                });
    }

    public void create(NewShow show, Actor admin) {
        tx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))::text", String.class,
                    "screen:" + show.screenId());
            if (count("SELECT count(*) FROM show WHERE show_id = ?", show.showId()) > 0) {
                requireSame(show);
                return;
            }
            List<String> tiers = jdbc.queryForList("SELECT DISTINCT tier FROM seat_template WHERE screen_id = ?",
                    String.class, show.screenId());
            if (tiers.isEmpty()) {
                throw new ApiException(404, "SCREEN_NOT_FOUND");
            }
            if (!show.prices().keySet().equals(java.util.Set.copyOf(tiers))
                    || show.prices().values().stream().anyMatch(p -> p < 100 || p > MAX_PRICE)) {
                throw new ApiException(400, "INVALID_PRICES");
            }
            if (count("SELECT count(*) FROM movie WHERE movie_id = ?", show.movieId()) == 0) {
                throw new ApiException(404, "MOVIE_NOT_FOUND");
            }
            Instant now = clock.instant();
            if (!show.startsAt().minus(cutoff).isAfter(now) || show.startsAt().isAfter(now.plus(Duration.ofDays(60)))) {
                throw new ApiException(400, "START_OUT_OF_RANGE");
            }
            if (count("SELECT count(*) FROM show WHERE screen_id = ? AND starts_at > ? AND starts_at < ?",
                    show.screenId(), Timestamp.from(show.startsAt().minus(Duration.ofHours(3))),
                    Timestamp.from(show.startsAt().plus(Duration.ofHours(3)))) > 0) {
                throw new ApiException(409, "SCREEN_BUSY");
            }
            int inserted = jdbc.update("INSERT INTO show (show_id, movie_id, screen_id, starts_at, booking_cutoff, hot) "
                    + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING", show.showId(), show.movieId(),
                    show.screenId(), Timestamp.from(show.startsAt()), Timestamp.from(show.startsAt().minus(cutoff)),
                    show.hot());
            if (inserted == 0) {
                throw new ApiException(409, "IDEMPOTENCY_KEY_REUSED");
            }
            show.prices().forEach((tier, price) -> jdbc.update(
                    "INSERT INTO show_price (show_id, tier, price_paise) VALUES (?, ?, ?)", show.showId(), tier, price));
            List<String> seats = jdbc.queryForList("SELECT seat_id FROM seat_template WHERE screen_id = ? "
                    + "ORDER BY row_label, seat_number", String.class, show.screenId());
            outbox.add(new EventDraft("ShowUpserted", show.showId().toString(), admin, null,
                    ShowSeeder.payload(show.showId(), show.hot(), seats)), ShowSeeder.TOPIC, show.showId().toString());
        });
    }

    /** A repeat of the same request is fine; the same key for another show is not. */
    private void requireSame(NewShow show) {
        Map<String, Long> prices = new HashMap<>();
        jdbc.query("SELECT tier, price_paise FROM show_price WHERE show_id = ?",
                rs -> {
                    prices.put(rs.getString("tier"), rs.getLong("price_paise"));
                }, show.showId());
        boolean same = count("SELECT count(*) FROM show WHERE show_id = ? AND movie_id = ? AND screen_id = ? "
                + "AND starts_at = ? AND hot = ?", show.showId(), show.movieId(), show.screenId(),
                Timestamp.from(show.startsAt()), show.hot()) == 1 && prices.equals(show.prices());
        if (!same) {
            throw new ApiException(409, "IDEMPOTENCY_KEY_REUSED");
        }
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }
}
```

`api/AdminShowController.java`:

```java
package dev.seatflow.catalog.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.catalog.show.AdminShows;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.admin.AdminGuard;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.admin.RecentLogin;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Admin only (the platform's rule for {@code /admin/**}). The body is parsed inside the guard, so it is audited. */
@RestController
@RequestMapping("/admin/v1/catalog")
public class AdminShowController {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final AdminGuard guard;
    private final AdminShows shows;

    public AdminShowController(AdminGuard guard, AdminShows shows) {
        this.guard = guard;
        this.shows = shows;
    }

    @GetMapping("/screens")
    public List<AdminShows.ScreenOption> screens(Authentication auth) {
        return guard.run(auth, "ListScreens", "screens", null, () -> {
            List<AdminShows.ScreenOption> list = shows.screens();
            guard.viewed(auth, "ListScreens", "screens");
            return list;
        });
    }

    @PostMapping("/shows")
    public ResponseEntity<Map<String, String>> create(
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody(required = false) String body, Authentication auth) {
        UUID showId = guard.run(auth, "CreateShow", target(key), null, () -> {
            RecentLogin.require(auth);
            AdminShows.NewShow show = parse(key, body);
            shows.create(show, new Actor(auth.getName(), "admin"));
            return show.showId();
        });
        return ResponseEntity.status(201).body(Map.of("showId", showId.toString()));
    }

    private static String target(String key) {
        try {
            return key == null ? "invalid-id" : UUID.fromString(key).toString();
        } catch (IllegalArgumentException e) {
            return "invalid-id";
        }
    }

    private static AdminShows.NewShow parse(String key, String raw) {
        if (key == null || key.isBlank()) {
            throw new ApiException(400, "IDEMPOTENCY_KEY_REQUIRED");
        }
        UUID showId;
        try {
            showId = UUID.fromString(key);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "INVALID_IDEMPOTENCY_KEY");
        }
        try {
            JsonNode body = JSON.readTree(raw == null ? "" : raw);
            JsonNode screen = body.path("screenId");
            JsonNode prices = body.path("prices");
            if (!screen.isTextual() || !prices.isObject() || !body.path("hot").isBoolean()) {
                throw new ApiException(400, "INVALID_REQUEST");
            }
            Map<String, Long> byTier = new LinkedHashMap<>();
            prices.fieldNames().forEachRemaining(tier -> {
                if (!prices.get(tier).isIntegralNumber()) {
                    throw new ApiException(400, "INVALID_PRICES");
                }
                byTier.put(tier, prices.get(tier).asLong());
            });
            return new AdminShows.NewShow(showId, UUID.fromString(body.path("movieId").asText()), screen.asText(),
                    Instant.parse(body.path("startsAt").asText()).truncatedTo(ChronoUnit.SECONDS),
                    body.path("hot").asBoolean(), byTier);
        } catch (JsonProcessingException | IllegalArgumentException | DateTimeParseException e) {
            throw new ApiException(400, "INVALID_REQUEST"); // never the parser's message: it quotes the input
        }
    }
}
```

In `ShowSeeder.create`, replace the insert so the hourly seeder does not put a slot on top of a hand-made show:

```java
            int inserted = jdbc.update("INSERT INTO show (show_id, movie_id, screen_id, starts_at, booking_cutoff, hot) "
                    + "SELECT ?, ?, ?, ?::timestamptz, ?::timestamptz, ? WHERE NOT EXISTS (SELECT 1 FROM show WHERE screen_id = ? "
                    + "AND starts_at > ? AND starts_at < ?) ON CONFLICT DO NOTHING",
                    showId, film, screen.id(), Timestamp.from(show.startsAt()), Timestamp.from(show.cutoff()),
                    show.hot(), screen.id(), Timestamp.from(show.startsAt().minus(Duration.ofHours(3))),
                    Timestamp.from(show.startsAt().plus(Duration.ofHours(3))));
```

(import `java.time.Duration`). The seeded slots are at least three hours apart, so they are unaffected.

Run `mvn -B verify -pl services/catalog -am`. Expected: PASS, `ShowSeederIT` included.

- [ ] **Step 3: Web rules, test first.** `admin/src/lib/show.test.ts`:

```ts
import { describe, expect, it } from "vitest";
import { toPaise, zonedIso } from "./show";

describe("show", () => {
  it("reads a time as the venue's clock", () => {
    expect(zonedIso("2027-01-05T18:00", "Asia/Kolkata")).toBe("2027-01-05T12:30:00.000Z");
    expect(zonedIso("2027-01-05T18:00", "UTC")).toBe("2027-01-05T18:00:00.000Z");
  });
  it("turns rupees into whole paise or nothing", () => {
    expect(toPaise("250")).toBe(25000);
    expect(toPaise("250.50")).toBe(25050);
    expect(toPaise("")).toBeNull();
    expect(toPaise("-1")).toBeNull();
    expect(toPaise("1.234")).toBeNull();
  });
});
```

`admin/src/lib/show.ts`:

```ts
/** `local` is a datetime-local value meant as the venue's wall clock. */
export function zonedIso(local: string, zone: string): string {
  const asUtc = Date.parse(`${local}:00Z`);
  const parts = Object.fromEntries(new Intl.DateTimeFormat("en-CA", {
    timeZone: zone, hourCycle: "h23", year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit",
  }).formatToParts(asUtc).map((p) => [p.type, p.value]));
  const shown = Date.parse(`${parts.year}-${parts.month}-${parts.day}T${parts.hour}:${parts.minute}:00Z`);
  return new Date(asUtc - (shown - asUtc)).toISOString();
}

export function toPaise(rupees: string): number | null {
  return /^\d{1,6}(\.\d{1,2})?$/.test(rupees) ? Math.round(Number(rupees) * 100) : null;
}
```

- [ ] **Step 4: `admin/src/pages/ShowsPage.tsx`.** Films come from the public `GET /v1/movies?size=50` (films that have a show on sale).

```tsx
import { type FormEvent, useEffect, useState } from "react";
import type { Movie, Page } from "../../../src/api/types";
import { Failed } from "../../../src/components/State";
import { dropDraft, takeDraft, useAuth } from "../auth";
import { toPaise, zonedIso } from "../lib/show";
import { words } from "../lib/words";
import { useApi } from "../useApi";

interface Screen { screenId: string; screenName: string; venueName: string; city: string; timezone: string; tiers: string[] }
interface Draft { movieId: string; screenId: string; local: string; hot: boolean; prices: Record<string, string>; key: string }
const DRAFT = "seatflow.admin.show";
const fresh = (): Draft => ({ movieId: "", screenId: "", local: "", hot: false, prices: {}, key: crypto.randomUUID() });

export function ShowsPage() {
  const api = useApi();
  const { confirmed } = useAuth();
  const [data, setData] = useState<{ movies: Movie[]; screens: Screen[] } | null>(null);
  const [failed, setFailed] = useState(false);
  const [round, setRound] = useState(0);
  const [draft, setDraft] = useState<Draft>(() => takeDraft<Draft>(DRAFT) ?? fresh());
  const [message, setMessage] = useState<string | null>(null);
  useEffect(() => dropDraft(DRAFT), []);

  useEffect(() => {
    let live = true;
    Promise.all([api<Page<Movie>>("/v1/movies?size=50"), api<Screen[]>("/admin/v1/catalog/screens")]).then(
      ([movies, screens]) => { if (live) { setData({ movies: movies.items, screens }); setFailed(false); } },
      () => { if (live) setFailed(true); },
    );
    return () => { live = false; };
  }, [api, round]);

  if (failed) return <main className="admin"><Failed what="The screens" onRetry={() => setRound(round + 1)} /></main>;
  if (!data) return <main className="admin"><p className="admin-note" role="status">Loading films and screens.</p></main>;

  const screen = data.screens.find((s) => s.screenId === draft.screenId);
  const change = (more: Partial<Draft>) => setDraft({ ...draft, ...more, key: crypto.randomUUID() });

  async function add(e: FormEvent) {
    e.preventDefault();
    if (!screen) return;
    const prices = Object.fromEntries(screen.tiers.map((tier) => [tier, toPaise(draft.prices[tier] ?? "")]));
    if (Object.values(prices).includes(null)) return setMessage("Give a price for every tier.");
    setMessage(null);
    if (!(await confirmed("/shows", DRAFT, draft))) return;
    try {
      await api("/admin/v1/catalog/shows", {
        method: "POST", idempotencyKey: draft.key,
        body: { movieId: draft.movieId, screenId: draft.screenId, hot: draft.hot, prices, startsAt: zonedIso(draft.local, screen.timezone) },
      });
      setDraft(fresh());
      setMessage("Show added. It is on sale in a few seconds.");
    } catch (error) {
      setMessage(words(error));
    }
  }

  return (
    <main className="admin">
      <h1>Add a show</h1>
      <p className="admin-note">A show on sale cannot be changed or cancelled.</p>
      {message && <p role="status">{message}</p>}
      <form className="admin-panel admin-form" onSubmit={add}>
        <label htmlFor="film">Film</label>
        <select id="film" required value={draft.movieId} onChange={(e) => change({ movieId: e.target.value })}>
          <option value="">Choose a film</option>
          {data.movies.map((m) => <option key={m.movieId} value={m.movieId}>{m.title}</option>)}
        </select>
        <label htmlFor="screen">Screen</label>
        <select id="screen" required value={draft.screenId} onChange={(e) => change({ screenId: e.target.value, prices: {} })}>
          <option value="">Choose a screen</option>
          {data.screens.map((s) => <option key={s.screenId} value={s.screenId}>{s.city}, {s.venueName}, {s.screenName}</option>)}
        </select>
        <label htmlFor="start">Starts (venue time)</label>
        <input id="start" type="datetime-local" required value={draft.local} onChange={(e) => change({ local: e.target.value })} />
        <label htmlFor="hot">High demand (waiting room)</label>
        <span><input id="hot" type="checkbox" checked={draft.hot} onChange={(e) => change({ hot: e.target.checked })} /></span>
        {screen?.tiers.flatMap((tier) => [
          <label key={`${tier}-label`} htmlFor={tier}>{tier[0] + tier.slice(1).toLowerCase()} price in rupees</label>,
          <input key={tier} id={tier} required inputMode="decimal" value={draft.prices[tier] ?? ""}
            onChange={(e) => change({ prices: { ...draft.prices, [tier]: e.target.value } })} />,
        ])}
        <span />
        <span><button type="submit" className="button">Add show</button></span>
      </form>
    </main>
  );
}
```

Add `{ path: "/shows", element: <ShowsPage /> }` to the router.

- [ ] **Step 5:** `make web-check`, `mvn -B verify -pl services/catalog -am` (PASS). Commit `feat(admin): add a show`.

---

### Task 7: Whole-stack check and documents

**Files:**
- Create: `tools/checks/admin.sh`
- Modify: `Makefile` (`smoke`), `docs/project-rules.md`, `web/DESIGN.md`, `docs/deferred-scope.md`

**Interfaces:**
- Consumes: everything above; `tools/lib.sh` (`http`, `assert_eq`, `kc_user_token`, `sql_as`, `pw`, `wait_for`, `uuid`, `GATEWAY_URL`).

- [ ] **Step 1: `tools/checks/admin.sh`.**

```bash
#!/usr/bin/env bash
# Admin console smoke check through the gateway: the role rule of each service, the console's origin, and an admin
# read reaching the audit trail. Needs the core stack (make up) and the Keycloak dev users.
. "$(dirname "$0")/../lib.sh"
echo "admin:"

CONSOLE=http://localhost:5174
c1="$(kc_user_token customer1)"
admin="$(kc_user_token admin1)"
for path in "/admin/v1/audit/events?showId=$(uuid)" /admin/v1/refunds/escalated /admin/v1/refund-policies/active /admin/v1/catalog/screens; do
  http GET "$GATEWAY_URL$path"
  assert_eq "no token on ${path%%\?*} is 401" "401" "$HTTP_CODE"
  http GET "$GATEWAY_URL$path" "$c1"
  assert_eq "a customer on ${path%%\?*} is 403" "403" "$HTTP_CODE"
  http GET "$GATEWAY_URL$path" "$admin"
  assert_eq "an admin on ${path%%\?*} is 200" "200" "$HTTP_CODE"
done

allowed="$(curl -sS -m 10 -o /dev/null -D - -X OPTIONS -H "Origin: $CONSOLE" -H 'Access-Control-Request-Method: POST' \
  -H 'Access-Control-Request-Headers: authorization,idempotency-key,content-type' \
  "$GATEWAY_URL/admin/v1/refund-policies" | tr -d '\r' | sed -n 's/^[Aa]ccess-[Cc]ontrol-[Aa]llow-[Oo]rigin: *//p')"
assert_eq "preflight allows the console" "$CONSOLE" "$allowed"

recorded() {
  [ "$(sql_as audit_app "$(pw audit APP)" \
    "SELECT count(*) > 0 FROM audit_event WHERE event_type = '$1' AND recorded_at > now() - interval '1 minute'")" = "t" ]
}
assert_succeeds "the admin read reaches the audit trail" wait_for 30 recorded AdminViewed
assert_succeeds "the refusal reaches the audit trail" wait_for 30 recorded AdminActionDenied

finish
```

Add `> bash tools/checks/admin.sh` to the Makefile's `smoke` after `audit.sh`.

- [ ] **Step 2: Run it** with `make up` then `bash tools/checks/admin.sh`. Expected: all ok. Then `make smoke` and `make lint`.

- [ ] **Step 3: By hand, once,** as `admin1` in the console: search, trace, open Refunds, publish the policy unchanged except one percent and publish it back, add a show and find it on the site. Report what was and was not done.

- [ ] **Step 4: Documents.**
  - `docs/project-rules.md`: gateway paragraph (the admin routes, the console origin, `/internal` and `/v1/provider` still unrouted); architecture line for `web/site/admin` and `make admin-dev`; Payment's two admin reads; Catalog's admin API; `AdminViewed` and `REAUTH_REQUIRED`; repository layout without `web/admin`; `make smoke` includes `admin.sh`.
  - `web/DESIGN.md`: a short section "Admin console": same tokens, components and motion; tables and one form; desktop only; no new direction.
  - `docs/deferred-scope.md`: row 12 and row 18 (create a show) done; rows 9, 10, 11 stay cut; add the open gaps listed in this plan.

- [ ] **Step 5: Commit** `docs(admin): smoke check and documents for the console`.

---

## Self-review

- Spec coverage: audit search and trace (Tasks 2, 3), refund policy (5), show management, create only (6), unlinked separate bundle, RBAC in services, short sessions (existing client settings), re-auth and every action audited (4). DLQ replay is left out on purpose (open question 1). Reconciliation mismatches in the console are a listed gap.
- Unverified when this plan was written (nothing was built or run): that Keycloak puts `auth_time` in access tokens (Task 4 step 6), and every command's expected result.
