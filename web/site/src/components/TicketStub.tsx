/*
 * One seat's ticket: the part with the code, which is kept, and the counterfoil that tears off below it. The token is
 * a credential: it reaches the page as a picture and goes nowhere else. Dark on light in both themes, for scanners.
 */
import { motion } from "motion/react";
import { renderSVG } from "uqr";
import type { TicketToken } from "../api/bookings";
import type { Tier } from "../api/types";
import { formatPaise } from "../lib/money";
import "./TicketStub.css";

const TIER_NAMES: Record<Tier, string> = { PREMIUM: "Premium", GOLD: "Gold", SILVER: "Silver" };

interface Props {
  ticket: TicketToken;
  seat?: { tier: Tier; pricePaise: number };
  film: string;
  place: string;
  when: string;
  torn: boolean;
  order: number;
}

export function TicketStub({ ticket, seat, film, place, when, torn, order }: Props) {
  const code = renderSVG(ticket.token, { ecc: "M", border: 3, blackColor: "#151311", whiteColor: "#fcfaf5" });
  return (
    <li className="ticket" data-torn={torn || undefined}>
      <div className="ticket-main">
        <header>
          <h2>{film}</h2>
          <p>{place}</p>
          <p>{when}</p>
        </header>
        <img data-testid="ticket-qr" alt={`Ticket for seat ${ticket.seatId}`}
          src={`data:image/svg+xml,${encodeURIComponent(code)}`} />
        <p className="ticket-seat">Seat <b className="num">{ticket.seatId}</b></p>
      </div>
      <motion.div className="ticket-foil" aria-hidden={torn} initial={false}
        animate={torn ? { y: 260, rotate: order % 2 ? -18 : 14, opacity: 0 } : { y: 0, rotate: 0, opacity: 1 }}
        transition={{ type: "spring", stiffness: 120, damping: 14, delay: torn ? order * 0.06 : 0 }}>
        <b className="num">{ticket.seatId}</b>
        {seat && <span>{TIER_NAMES[seat.tier]}<em className="num">{formatPaise(seat.pricePaise)}</em></span>}
      </motion.div>
    </li>
  );
}
