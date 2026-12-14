/* The sign-in rules that need no browser, so they can be tested against a fake manager. */
export interface SessionUser {
  access_token: string; expired?: boolean; state?: unknown;
  profile: { sub?: string; given_name?: string; name?: string; preferred_username?: string; email?: string };
}
export interface Manager {
  getUser(): Promise<SessionUser | null>;
  signinSilent(): Promise<SessionUser | null>;
  removeUser(): Promise<void>;
  signinRedirectCallback(): Promise<SessionUser>;
}

/** Only a path on this site. `//host` and `/\host` leave it; the callback itself would loop. */
export function safeReturnTo(state: unknown): string {
  return typeof state === "string" && /^\/(?![/\\])/.test(state) && !state.startsWith("/auth/") ? state : "/";
}

export function userName(profile: SessionUser["profile"]): string {
  const full = profile.given_name ?? profile.name ?? profile.preferred_username?.split("@")[0];
  return full?.trim().split(/\s+/)[0] || "You";
}

/** The access token, renewed if it ran out. A session that cannot be renewed is forgotten. */
export async function accessToken(manager: Manager): Promise<string | null> {
  let user = await manager.getUser();
  if (user?.expired) {
    user = await manager.signinSilent().catch(() => null);
    if (!user) await manager.removeUser();
  }
  return user?.access_token ?? null;
}

const exchanges = new WeakMap<Manager, Promise<string>>();

/** The code in the callback address works once; StrictMode runs effects twice. */
export function completeSignIn(manager: Manager): Promise<string> {
  let done = exchanges.get(manager);
  if (!done) {
    done = manager.signinRedirectCallback().then((user) => safeReturnTo(user.state));
    exchanges.set(manager, done);
  }
  return done;
}
