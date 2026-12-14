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
