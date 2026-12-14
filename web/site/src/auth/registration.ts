import type { UserManagerSettings } from "oidc-client-ts";

/**
 * The sign-in request, sent to Keycloak's registration page. The standard `prompt=create` is ignored by the Keycloak
 * the stack runs (26.0; support came in 26.1), which shows the sign-in form instead. The code comes back to the same
 * callback and is exchanged by the ordinary manager: the state is in the same storage.
 */
export const registrationSettings = (base: UserManagerSettings): UserManagerSettings => ({
  ...base,
  metadata: {
    issuer: base.authority,
    authorization_endpoint: `${base.authority}/protocol/openid-connect/registrations`,
  },
});
