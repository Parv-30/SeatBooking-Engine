import { expect, test } from "@playwright/test";
import { mailed } from "./mail";

test("a new account opens the mailed link to sign in, and can reset its password", async ({ page }) => {
  const name = `e2e${Date.now()}`;
  const email = `${name}@seatflow.local`;
  const password = `pw-${crypto.randomUUID()}`;
  const signedIn = page.getByRole("button", { name: "Sign out" });

  await page.goto("/");
  await page.getByRole("button", { name: "Create account" }).click();
  await page.locator("#username").fill(name);
  await page.locator("#password").fill(password);
  await page.locator("#password-confirm").fill(password);
  await page.locator("#email").fill(email);
  await page.locator("#firstName").fill("Nia");
  await page.locator("#lastName").fill("Test");
  await page.locator("#kc-register-form [type=submit]").click();
  await expect(page.locator("#kc-page-title")).toContainText(/check your email/i);

  const verification = await mailed(email, "Verify email");
  expect(verification.from).toContain("SeatFlow");
  await page.goto(verification.link);
  await expect(signedIn).toBeVisible();

  await signedIn.click();
  await page.getByRole("button", { name: "Sign in" }).click();
  await page.getByRole("link", { name: /forgot password/i }).click();
  await page.locator("#username").fill(email);
  await page.locator("#kc-reset-password-form [type=submit]").click();

  const reset = await mailed(email, "Reset password");
  expect(reset.from).toContain("SeatFlow");
  await page.goto(reset.link);
  const changed = `pw-${crypto.randomUUID()}`;
  await page.locator("#password-new").fill(changed);
  await page.locator("#password-confirm").fill(changed);
  await page.locator("#kc-passwd-update-form [type=submit]").click();
  await expect(signedIn).toBeVisible();
});
