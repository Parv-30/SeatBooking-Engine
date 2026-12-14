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
  /** Set when Keycloak could not be reached. */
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
