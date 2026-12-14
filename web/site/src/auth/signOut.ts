/*
 * Signing out removes the user before the browser has left for Keycloak's logout. A page that needs a user would start a
 * sign-in in that gap and take the navigation over, so sign-in does nothing while leaving.
 */
export function signOutGate(
  session: { signoutRedirect(): Promise<void>; removeUser(): Promise<void> }, goHome: () => void,
) {
  let leaving = false;
  return {
    signOut(): void {
      leaving = true;
      session.signoutRedirect().catch(async () => {
        await session.removeUser().catch(() => undefined);
        // signed out here only; a protected page would wait for a sign-in that must not start by itself
        leaving = false;
        goHome();
      });
    },
    signIn(go: () => void): void {
      if (!leaving) go();
    },
    /** For `pageshow`: a page brought back by the Back button is no longer leaving. */
    stay(): void {
      leaving = false;
    },
  };
}
