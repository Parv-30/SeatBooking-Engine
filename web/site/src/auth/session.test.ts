import { expect, test, vi } from "vitest";
import { accessToken, completeSignIn, safeReturnTo, type Manager, type SessionUser, userName } from "./session";

const user = (extra: Partial<SessionUser> = {}): SessionUser =>
  ({ access_token: "at", expired: false, profile: {}, ...extra });
const fake = (over: Partial<Manager>): Manager => ({
  getUser: async () => null, signinSilent: async () => null, removeUser: async () => {},
  signinRedirectCallback: async () => user(), ...over,
});

test.each([
  ["/movies/1?date=2026-12-13", "/movies/1?date=2026-12-13"],
  ["//evil.example", "/"],
  ["/\\evil.example", "/"],
  ["https://evil.example", "/"],
  [undefined, "/"],
  [7, "/"],
  ["/auth/callback?code=x", "/"],
])("return address %s becomes %s", (state, path) => expect(safeReturnTo(state)).toBe(path));

test("signed out means no token", async () => {
  await expect(accessToken(fake({}))).resolves.toBeNull();
});

test("a live token is used as it is", async () => {
  const signinSilent = vi.fn(async () => null);
  await expect(accessToken(fake({ getUser: async () => user(), signinSilent }))).resolves.toBe("at");
  expect(signinSilent).not.toHaveBeenCalled();
});

test("an expired token is renewed first", async () => {
  const manager = fake({
    getUser: async () => user({ expired: true }), signinSilent: async () => user({ access_token: "new" }),
  });
  await expect(accessToken(manager)).resolves.toBe("new");
});

test("a session that cannot be renewed is dropped", async () => {
  const removeUser = vi.fn(async () => {});
  const manager = fake({
    getUser: async () => user({ expired: true }),
    signinSilent: async () => { throw new Error("invalid_grant"); }, removeUser,
  });
  await expect(accessToken(manager)).resolves.toBeNull();
  expect(removeUser).toHaveBeenCalledOnce();
});

test("the callback code is exchanged once, however often the page asks", async () => {
  const signinRedirectCallback = vi.fn(async () => user({ state: "/movies" }));
  const manager = fake({ signinRedirectCallback });
  const [a, b] = await Promise.all([completeSignIn(manager), completeSignIn(manager)]);
  expect([a, b]).toEqual(["/movies", "/movies"]);
  expect(signinRedirectCallback).toHaveBeenCalledOnce();
});

test.each([
  [{ given_name: "Asha", name: "Asha Rao", email: "a@example.test" }, "Asha"],
  [{ name: "Asha Rao" }, "Asha"],
  [{ preferred_username: "asha@example.test" }, "asha"],
  [{}, "You"],
])("greets by first name %#", (profile, name) => expect(userName(profile)).toBe(name));
