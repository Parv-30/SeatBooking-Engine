import { expect, type Page } from "@playwright/test";

export const CARD = "4111111111111111";

export async function signIn(page: Page, username = "customer1") {
  const password = process.env.DEV_USER_PASSWORD;
  if (!password) throw new Error("DEV_USER_PASSWORD is not set; run these flows with make web-e2e");
  await page.goto("/");
  await page.getByRole("button", { name: "Sign in" }).click();
  await page.locator("#username").fill(username);
  await page.locator("#password").fill(password);
  await page.locator("#kc-login").click();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
}

/** The date in India `days` from now, as the film page's address writes it. */
const dateIn = (days: number) =>
  new Date(Date.now() + days * 86_400_000).toLocaleDateString("en-CA", { timeZone: "Asia/Kolkata" });

/** A show three days out (more than 48 h, so a cancel refunds 90%) that has no waiting room. */
export async function openShow(page: Page) {
  await page.goto("/movies");
  const posters = page.locator("a.poster[href^='/movies/']");
  await expect(posters.first()).toBeVisible();
  const films = await posters.evaluateAll((nodes) => [...new Set(nodes.map((n) => n.getAttribute("href")!))]);
  for (const film of films) {
    await page.goto(`${film}?date=${dateIn(3)}`);
    await expect(page.locator(".venues, .showtimes .notice")).toBeVisible();
    const block = page.locator(".venues a.time:not([data-hot])").first();
    if (await block.isVisible()) return block.click();
  }
  throw new Error("no show without a waiting room three days out; run make seed");
}

/** Chooses random free seats, so repeated runs do not collide, and pays for them with the succeeding test card. */
export async function bookSeats(page: Page, count: number) {
  const free = page.locator('[data-seat][data-state="AVAILABLE"]');
  await expect(free.first()).toBeVisible();
  const ids = await free.evaluateAll((nodes) => nodes.map((n) => n.getAttribute("data-seat")!));
  for (let i = 0; i < count; i++) {
    const [id] = ids.splice(Math.floor(Math.random() * ids.length), 1);
    await page.locator(`[data-seat="${id}"]`).click();
  }
  await page.getByRole("button", { name: "Hold seats" }).click();
  await page.getByRole("button", { name: "Continue to payment" }).click();
  await payByCard(page, CARD);
  await expect(page.getByTestId("ticket-qr")).toHaveCount(count, { timeout: 60_000 });
}

export async function payByCard(page: Page, number: string) {
  await page.getByLabel("Card number").fill(number);
  await page.getByLabel("Expiry month").fill("12");
  await page.getByLabel("Expiry year").fill(String(new Date().getFullYear() + 3));
  await page.getByLabel("CVC").fill("123");
  await page.getByRole("button", { name: /^Pay / }).click();
}
