/*
 * The payment as it moves between the two systems: SeatFlow (seats, ticket) and Ledger, the separate payment provider
 * (card, charge, refund). Every state comes from the booking as the server sent it, or from the card service's answer
 * in this browser. Nothing moves on a clock, and what the API cannot tell apart is one step: the charge, its record and
 * the confirmation back to SeatFlow are seen only together, when the booking moves past waiting for payment.
 */
import type { Booking } from "../api/bookings";
import { formatPaise } from "./money";
import { phaseOf } from "./phase";

export type StepState = "done" | "active" | "todo" | "unsure" | "stopped" | "skipped";

export interface Step {
  id: "seats" | "card" | "charge" | "ticket" | "refund";
  by: "seatflow" | "ledger";
  state: StepState;
  title: string;
  text: string;
}

/**
 * What this browser knows before the booking does: the card is on its way to Ledger, Ledger has answered with a token,
 * or the token's trip to SeatFlow has had no answer.
 */
export type CardSignal = "sending" | "tokenized" | "unanswered";

type Booked = Pick<Booking, "status" | "paymentRequested" | "refund" | "amountPaise" | "showCancelled">;

const step = (id: Step["id"], state: StepState, title: string, text: string): Step =>
  ({ id, by: id === "seats" || id === "ticket" ? "seatflow" : "ledger", state, title, text });

const seats = (state: StepState, title: string, text: string) => step("seats", state, title, text);
const card = (state: StepState, title: string, text: string) => step("card", state, title, text);
const charge = (state: StepState, title: string, text: string) => step("charge", state, title, text);
const ticket = (state: StepState, title: string, text: string) => step("ticket", state, title, text);
const refund = (state: StepState, title: string, text: string) => step("refund", state, title, text);

const RESERVED = () => seats("done", "Seats reserved", "Held for you by SeatFlow.");
const CARD_SENT = () => card("done", "Card sent to Ledger", "SeatFlow gets a token, never the number.");
const CARD_NOT_SENT = () => card("skipped", "Card not sent", "No payment was asked for.");
const CHARGED = () => charge("done", "Card charged", "Ledger recorded it and confirmed it to SeatFlow.");
const NOT_CHARGED = () => charge("skipped", "No charge", "Nothing was charged.");
const NO_TICKET = () => ticket("skipped", "No ticket", "Nothing was issued.");
const TICKET_LATER = () => ticket("todo", "Ticket", "SeatFlow issues it after Ledger confirms.");

function refundStep(booking: Booked, charged: boolean): Step {
  const amount = formatPaise(booking.refund?.amountPaise ?? booking.amountPaise);
  const status = booking.status === "REFUNDED" ? "SETTLED" : booking.refund?.status;
  if (status === "SETTLED") return refund("done", "Refunded", `Ledger has sent ${amount} back to your card.`);
  if (status === "FAILED_ESCALATED") {
    return refund("unsure", "Refund delayed", `${amount} is owed to your card. Our team is on it.`);
  }
  if (status === "UNKNOWN") return refund("unsure", "Refund not confirmed", `Ledger has not confirmed ${amount} yet.`);
  if (!charged) return refund("todo", "Refund if charged", "If your card was charged, the full amount comes back.");
  return refund("active", "Refund on its way", `Ledger is sending ${amount} back to your card.`);
}

function beforePaying(signal: CardSignal | undefined): Step[] {
  const sent = signal === "tokenized" || signal === "unanswered";
  return [
    RESERVED(),
    sent ? card("done", "Card taken by Ledger", "Ledger gave back a token. SeatFlow never gets the number.")
      : signal === "sending" ? card("active", "Sending card to Ledger", "Straight from your browser, not through SeatFlow.")
        : card("active", "Your card, to Ledger", "The number you type goes to Ledger only."),
    signal === "unanswered"
      ? charge("unsure", "No answer yet", "We have not heard whether SeatFlow got your payment.")
      : charge("todo", "Charge and confirm", "Ledger charges the card and confirms it to SeatFlow."),
    TICKET_LATER(),
  ];
}

export function journeyOf(booking: Booked, signal?: CardSignal): Step[] {
  const phase = phaseOf(booking);
  const { status, paymentRequested: asked } = booking;

  if (phase === "cancelled") {
    const steps = [
      status === "CANCELLED"
        ? seats("done", "Seats released", "Back on sale.")
        : seats("active", "Releasing seats", "SeatFlow is putting them back on sale."),
      CARD_SENT(), CHARGED(),
      ticket("stopped", "Ticket cancelled", "It can no longer be used."),
    ];
    return booking.refund ? [...steps, refundStep(booking, true)] : steps;
  }

  // a refund, or a status only a refund leads to, is the server saying that money was taken
  const charged = !!booking.refund || status === "REFUND_PENDING" || status === "REFUNDED";
  if (charged || phase === "refunding") {
    return [
      seats("stopped", "Seats not kept", "SeatFlow could not give you these seats."),
      asked || charged ? CARD_SENT() : CARD_NOT_SENT(),
      charged ? CHARGED() : charge("unsure", "Charge not known", "It is not known whether your card was charged."),
      NO_TICKET(),
      refundStep(booking, charged),
    ];
  }

  switch (phase) {
    case "reserving":
      return [
        seats("active", "Reserving seats", "SeatFlow is writing them down as yours."),
        card("todo", "Your card, to Ledger", "The number you type goes to Ledger only."),
        charge("todo", "Charge and confirm", "Ledger charges the card and confirms it to SeatFlow."),
        TICKET_LATER(),
      ];
    case "pay": return beforePaying(signal);
    case "confirmed":
      return [RESERVED(), CARD_SENT(), CHARGED(), ticket("done", "Ticket issued", "Seats confirmed by SeatFlow.")];
    case "expired":
      return [
        seats("stopped", "Seats released", booking.showCancelled ? "The show was cancelled." : "The time to pay ran out."),
        CARD_NOT_SENT(), NOT_CHARGED(), NO_TICKET(),
      ];
    case "failed":
      return status === "FAILED_PAYMENT"
        ? [
          seats("done", "Seats let go", "They were reserved, then released."),
          asked ? CARD_SENT() : CARD_NOT_SENT(),
          charge("stopped", "Payment did not go through", "Nothing was charged."),
          NO_TICKET(),
        ]
        : [
          seats("stopped", "Seats not reserved", "Someone else has them."),
          asked ? CARD_SENT() : CARD_NOT_SENT(), NOT_CHARGED(), NO_TICKET(),
        ];
  }

  // what is left is still moving: waiting for Ledger, confirming seats, or a status this page does not know
  const cardStep = asked ? CARD_SENT() : card("unsure", "Card not known", "SeatFlow has not said it has a payment.");
  if (status === "CONFIRMING_SEATS") {
    return [RESERVED(), CARD_SENT(), CHARGED(),
      ticket("active", "Confirming seats", "SeatFlow is issuing your ticket.")];
  }
  if (status === "AWAITING_PAYMENT") {
    return [RESERVED(), cardStep,
      charge("active", "Waiting for Ledger", "SeatFlow has your payment and waits for Ledger to confirm it."),
      TICKET_LATER()];
  }
  if (status === "PAYMENT_UNKNOWN") {
    return [RESERVED(), cardStep,
      charge("unsure", "Not confirmed either way", "This is not a failure. SeatFlow is still asking Ledger."),
      TICKET_LATER()];
  }
  return [seats("unsure", "Seats", "Still being worked on."), cardStep,
    charge("unsure", "Charge not known", "No confirmation from Ledger is shown yet."), TICKET_LATER()];
}
