import { expect, test } from "@playwright/test";
import { bookSeats, CARD, openShow, signIn } from "./helpers";

test("books two seats; the card number goes to the card service and nowhere else", async ({ page }) => {
  const carriers: string[] = [];
  page.on("request", (request) => {
    if (request.url().includes(CARD) || request.postData()?.includes(CARD)) carriers.push(new URL(request.url()).pathname);
  });
  await signIn(page);
  await openShow(page);
  await bookSeats(page, 2);
  expect(carriers).toEqual(["/v1/card-tokens"]);
});
