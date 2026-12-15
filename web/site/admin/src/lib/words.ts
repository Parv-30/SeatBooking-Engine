import { ApiError } from "../../../src/api/http";

const WORDS: Record<string, string> = {
  UNAUTHORIZED: "Your sign-in has ended. Sign out, then sign in again.",
  FORBIDDEN: "This account is not allowed to do that.",
  REAUTH_REQUIRED: "Confirm it is you, then try again.",
  BAD_FILTER: "Use letters, digits, dots, dashes and underscores only.",
  AUDIT_UNAVAILABLE: "The search could not be recorded, so nothing is shown. Try again.",
  NOT_ESCALATED: "This refund no longer needs a retry.",
  INVALID_SLABS: "Those rules are not allowed. Each row must start later and refund no less than the row under it.",
  MOVIE_NOT_FOUND: "That film is no longer there. Reload the page and pick again.",
  SCREEN_NOT_FOUND: "That screen is no longer there. Reload the page and pick again.",
  SCREEN_BUSY: "That screen has a show within three hours of this time.",
  START_OUT_OF_RANGE: "Pick a time after the booking cutoff and within 60 days.",
  SHOW_STARTED: "That show has already started, so it cannot be cancelled.",
  SHOW_NOT_FOUND: "That show is no longer there. Refresh the list.",
  INVALID_PRICES: "Give a price between ₹1 and ₹100,000 for every tier.",
  TOO_MANY_REQUESTS: "Too many requests. Wait a moment.",
  UNREACHABLE: "Nothing answered. Try again in a moment.",
};

export const words = (error: unknown) =>
  (error instanceof ApiError && WORDS[error.code]) || "That did not work. Try again.";
