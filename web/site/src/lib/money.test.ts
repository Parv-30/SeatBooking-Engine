import { expect, test } from "vitest";
import { formatPaise } from "./money";

test.each([
  [25000, "₹250"],
  [22550, "₹225.50"],
  [12500000, "₹1,25,000"],
  [0, "₹0"],
])("%i paise is %s", (paise, text) => expect(formatPaise(paise)).toBe(text));
