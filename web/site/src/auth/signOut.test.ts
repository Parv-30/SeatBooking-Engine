import { expect, test, vi } from "vitest";
import { signOutGate } from "./signOut";

/** A manager whose logout stays pending, as a navigation does, until the test settles it. */
function fake() {
  let fail!: (cause: Error) => void;
  const session = {
    signoutRedirect: vi.fn(() => new Promise<void>((_, reject) => { fail = reject; })),
    removeUser: vi.fn(() => Promise.resolve()),
  };
  const goHome = vi.fn();
  return { session, goHome, gate: signOutGate(session, goHome), fail: () => fail(new Error("unreachable")) };
}

test("starts no sign-in while the browser is leaving to sign out", () => {
  const { gate, session } = fake();
  const signIn = vi.fn();
  gate.signIn(signIn);
  expect(signIn).toHaveBeenCalledTimes(1);
  gate.signOut();
  gate.signIn(signIn);
  expect(signIn).toHaveBeenCalledTimes(1);
  expect(session.signoutRedirect).toHaveBeenCalledTimes(1);
});

test("a page shown again can sign in", () => {
  const { gate } = fake();
  const signIn = vi.fn();
  gate.signOut();
  gate.stay();
  gate.signIn(signIn);
  expect(signIn).toHaveBeenCalledTimes(1);
});

test("a logout that cannot start signs out here, goes home and lets sign-in work again", async () => {
  const { gate, session, goHome, fail } = fake();
  const signIn = vi.fn();
  gate.signOut();
  fail();
  await vi.waitFor(() => expect(goHome).toHaveBeenCalledTimes(1));
  expect(session.removeUser).toHaveBeenCalledTimes(1);
  gate.signIn(signIn);
  expect(signIn).toHaveBeenCalledTimes(1);
});
