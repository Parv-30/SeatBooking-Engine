import { UserManager } from "oidc-client-ts";
import { createContext, type ReactNode, useContext, useEffect, useMemo, useState } from "react";
import { useLocation } from "react-router";
import { registrationSettings } from "./registration";
import { accessToken, type SessionUser, userName } from "./session";
import { signOutGate } from "./signOut";

const AUTHORITY = import.meta.env.VITE_KEYCLOAK_AUTHORITY ?? "http://localhost:8080/realms/seatflow";
/** Keycloak's own page for the name, email and password. */
export const ACCOUNT_URL = `${AUTHORITY}/account`;

const SETTINGS = {
  authority: AUTHORITY,
  client_id: "seatflow-site",
  redirect_uri: `${location.origin}/auth/callback`,
  post_logout_redirect_uri: `${location.origin}/`,
  response_type: "code",
  scope: "openid profile email",
};

export const manager = new UserManager(SETTINGS);
const registration = new UserManager(registrationSettings(SETTINGS));
const gate = signOutGate(manager, () => location.assign("/"));

interface Auth {
  /** `name` is the first name, for the header; `fullName` is for the profile. */
  user: { id: string; name: string; fullName: string; email: string } | null;
  ready: boolean;
  /** Set when Keycloak could not be reached. */
  problem: string | null;
  signIn(returnTo?: string): void;
  register(): void;
  signOut(): void;
  token(): Promise<string | null>;
}

const AuthContext = createContext<Auth | null>(null);

const here = () => location.pathname + location.search;

export function AuthProvider({ children }: { children: ReactNode }) {
  const [session, setSession] = useState<{ user: SessionUser | null; ready: boolean }>({ user: null, ready: false });
  const [problem, setProblem] = useState<string | null>(null);

  useEffect(() => {
    let live = true;
    const loaded = (user: SessionUser) => setSession({ user, ready: true });
    const unloaded = () => setSession({ user: null, ready: true });
    manager.events.addUserLoaded(loaded);
    manager.events.addUserUnloaded(unloaded);
    window.addEventListener("pageshow", gate.stay);
    void accessToken(manager)
      .then(() => manager.getUser())
      .catch(() => null)
      // a sign-in that finished meanwhile is newer than this read
      .then((user) => { if (live) setSession((now) => (now.ready ? now : { user, ready: true })); });
    return () => {
      live = false;
      manager.events.removeUserLoaded(loaded);
      manager.events.removeUserUnloaded(unloaded);
      window.removeEventListener("pageshow", gate.stay);
    };
  }, []);

  useEffect(() => {
    if (!problem) return;
    const timer = setTimeout(() => setProblem(null), 6000);
    return () => clearTimeout(timer);
  }, [problem]);

  // coming back with the browser's Back button must not leave an old message
  const actions = useMemo(() => {
    const attempt = (go: () => Promise<void>) => {
      setProblem(null);
      go().catch(() => setProblem("Sign in is not reachable right now. Try again in a moment."));
    };
    return {
      signIn: (returnTo = here()) => gate.signIn(() => attempt(() => manager.signinRedirect({ state: returnTo }))),
      register: () => attempt(() => registration.signinRedirect({ state: here() })),
      signOut: gate.signOut,
      token: () => accessToken(manager),
    };
  }, []);

  const profile = session.user?.profile;
  const value: Auth = {
    user: profile ? {
      id: profile.sub ?? profile.email ?? "", name: userName(profile), fullName: profile.name ?? userName(profile),
      email: profile.email ?? "",
    } : null,
    ready: session.ready,
    problem,
    ...actions,
  };
  return <AuthContext value={value}>{children}</AuthContext>;
}

export function useAuth(): Auth {
  const auth = useContext(AuthContext);
  if (!auth) throw new Error("useAuth needs an AuthProvider");
  return auth;
}

/** For pages that only make sense signed in: goes to Keycloak and comes back here. */
export function RequireAuth({ children }: { children: ReactNode }): ReactNode {
  const { user, ready, problem, signIn } = useAuth();
  const { pathname, search } = useLocation();
  useEffect(() => {
    if (ready && !user) signIn(pathname + search);
  }, [ready, user, signIn, pathname, search]);
  if (user) return children;
  return (
    <main className="missing">
      <h1>{problem ?? "Taking you to sign in"}</h1>
      {problem && <p><button type="button" className="button" onClick={() => signIn()}>Try again</button></p>}
    </main>
  );
}
