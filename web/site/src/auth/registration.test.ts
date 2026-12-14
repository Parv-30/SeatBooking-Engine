import { InMemoryWebStorage, OidcClient, WebStorageStateStore } from "oidc-client-ts";
import { expect, test } from "vitest";
import { registrationSettings } from "./registration";

const AUTHORITY = "http://localhost:8080/realms/seatflow";

test("creating an account opens Keycloak's registration page, with the same PKCE request", async () => {
  const client = new OidcClient(registrationSettings({
    authority: AUTHORITY, client_id: "seatflow-site", redirect_uri: "http://localhost:5173/auth/callback",
    stateStore: new WebStorageStateStore({ store: new InMemoryWebStorage() }),
  }));
  const url = new URL((await client.createSigninRequest({ state: "/movies" })).url);
  expect(url.origin + url.pathname).toBe(`${AUTHORITY}/protocol/openid-connect/registrations`);
  expect(url.searchParams.get("client_id")).toBe("seatflow-site");
  expect(url.searchParams.get("response_type")).toBe("code");
  expect(url.searchParams.get("code_challenge_method")).toBe("S256");
});
