import { expect, test } from "vitest";
import { cancelBlocked } from "./reasons";

const quote = { percent: 0, refundPaise: 0, feePaise: 100, cancellable: false, reason: "TOO_LATE" };

test("explains why a cancel is not offered", () => {
  expect(cancelBlocked(quote)).toBe("Cancellation closes 4 hours before the show.");
  expect(cancelBlocked({ ...quote, reason: "NOTHING_TO_REFUND" })).toBe("This booking has nothing to refund.");
  expect(cancelBlocked({ ...quote, cancellable: true, reason: null })).toBeNull();
});
