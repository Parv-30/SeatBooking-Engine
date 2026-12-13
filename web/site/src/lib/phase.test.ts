import { expect, test } from "vitest";
import { phaseOf } from "./phase";

test.each([
  ["PENDING", false, "reserving"], ["RESERVING_SEATS", false, "reserving"],
  ["AWAITING_PAYMENT", false, "pay"], ["AWAITING_PAYMENT", true, "processing"],
  ["PAYMENT_UNKNOWN", true, "processing"], ["CONFIRMING_SEATS", true, "processing"],
  ["CONFIRMED", true, "confirmed"], ["FAILED_SEATS_UNAVAILABLE", false, "failed"],
  ["FAILED_PAYMENT", true, "failed"], ["EXPIRED", false, "expired"],
  ["COMPENSATING", true, "refunding"], ["REFUND_PENDING", true, "refunding"], ["REFUNDED", true, "refunded"],
  ["CANCELLATION_PENDING", true, "cancelled"], ["CANCELLED", true, "cancelled"],
  ["SOMETHING_NEW", true, "processing"],
] as const)("%s (paid %s) is %s", (status, paymentRequested, phase) => {
  expect(phaseOf({ status, paymentRequested })).toBe(phase);
});
