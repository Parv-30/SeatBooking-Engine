import { expect, test } from "@playwright/test";
import { bookSeats, openShow, signIn } from "./helpers";

test("cancels a booking with a 90% refund, and the refund arrives", async ({ page }) => {
  await signIn(page);
  await openShow(page);
  await bookSeats(page, 1);
  const id = new URL(page.url()).pathname.split("/").pop()!;
  await page.goto("/bookings");
  const booking = page.locator(`[data-booking="${id}"]`);
  await booking.getByRole("button", { name: "Cancel booking" }).click();
  await expect(booking).toContainText("90%");
  await booking.getByRole("button", { name: "Confirm cancel" }).click();
  await expect(booking.getByText("Refunded")).toBeVisible({ timeout: 90_000 });
});
