import { animate, useReducedMotion } from "motion/react";
import { Fragment, type KeyboardEvent, useEffect, useRef, useState } from "react";
import type { SeatDef, SeatState, Tier } from "../api/types";
import { formatPaise } from "../lib/money";
import { rippleDelays } from "../lib/ripple";
import type { SeatRow } from "../lib/seats";
import "./SeatMap.css";

interface Props {
  rows: SeatRow[];
  states: ReadonlyMap<string, SeatState>;
  selected: ReadonlySet<string>;
  /** Seats other people just changed; a new array starts a new ripple. */
  changed: readonly string[];
  prices: Record<Tier, number>;
  onToggle(seatId: string): void;
}

const TIER_NAMES: Record<Tier, string> = { PREMIUM: "Premium", GOLD: "Gold", SILVER: "Silver" };

export function SeatMap({ rows, states, selected, changed, prices, onToggle }: Props) {
  const nodes = useRef(new Map<string, HTMLButtonElement>());
  const reduce = useReducedMotion();
  const [focus, setFocus] = useState(rows[0]?.seats[0]?.seatId ?? "");

  useEffect(() => {
    if (reduce || changed.length === 0) return;
    const all: SeatDef[] = rows.flatMap((r) => r.seats);
    for (const [id, delay] of rippleDelays(changed, all)) {
      nodes.current.get(id)?.animate(
        [{ transform: "scale(1)" }, { transform: "translateY(-6px) scale(1.2)" }, { transform: "scale(1)" }],
        { duration: 460, delay, easing: "cubic-bezier(.34,1.56,.64,1)" },
      );
    }
    for (const id of changed) {
      nodes.current.get(id)?.parentElement?.animate(
        [{ opacity: 0.6, transform: "scale(0.6)" }, { opacity: 0, transform: "scale(3.6)" }],
        { duration: 800, easing: "cubic-bezier(.2,.9,.2,1)", pseudoElement: "::after" },
      );
    }
  }, [changed, reduce, rows]);

  const toggle = (id: string) => {
    const node = nodes.current.get(id);
    if (node && !reduce) animate(node, { scale: [0.6, 1] }, { type: "spring", stiffness: 600, damping: 18 });
    onToggle(id);
  };

  // one tab stop for the whole map, arrow keys move inside it
  const move = (e: KeyboardEvent, r: number, c: number) => {
    const step = { ArrowLeft: [0, -1], ArrowRight: [0, 1], ArrowUp: [-1, 0], ArrowDown: [1, 0] }[e.key];
    if (!step) return;
    e.preventDefault();
    const next = rows[r + step[0]]?.seats[c + step[1]];
    if (next) { setFocus(next.seatId); nodes.current.get(next.seatId)?.focus(); }
  };

  return (
    <div className="seatmap" role="group" aria-label="Seat map">
      <div className="screen" aria-hidden="true">
        <span className="beam" />
        <span className="arc" />
        <span className="screen-name">Screen</span>
      </div>
      {rows.map((row, r) => (
        <Fragment key={row.row}>
          {rows[r - 1]?.tier !== row.tier && (
            <div className="tierline">{TIER_NAMES[row.tier]} {formatPaise(prices[row.tier])}</div>
          )}
          <div className="seatrow" style={{ animationDelay: `${150 + r * (rows.length > 10 ? 28 : 70)}ms` }}>
            <span className="rowname" aria-hidden="true">{row.row}</span>
            {row.seats.map((seat, c) => {
              const state = states.get(seat.seatId) ?? "AVAILABLE";
              const mine = selected.has(seat.seatId);
              const taken = state !== "AVAILABLE" && !mine;
              // the rows bow slightly toward the screen
              const bow = Math.round(((c - (row.seats.length - 1) / 2) / row.seats.length) ** 2 * -34);
              return (
                <span className="slot" key={seat.seatId} data-aisle={c === 4 || c === 14 || undefined}
                  style={{ translate: `0 ${bow}px` }}>
                  <button type="button" className="seat" data-seat={seat.seatId} data-tier={seat.tier}
                    data-state={mine ? "SELECTED" : state} aria-pressed={mine} aria-disabled={taken}
                    tabIndex={focus === seat.seatId ? 0 : -1}
                    aria-label={`Row ${seat.row} seat ${seat.number}, ${seat.tier.toLowerCase()}, ${formatPaise(prices[seat.tier])}, ${mine ? "selected" : taken ? "taken" : "available"}`}
                    ref={(node) => { if (node) nodes.current.set(seat.seatId, node); }}
                    onKeyDown={(e) => move(e, r, c)} onFocus={() => setFocus(seat.seatId)}
                    onClick={() => { if (!taken) toggle(seat.seatId); }}>
                    {state === "CONFIRMED" ? "" : seat.number}
                  </button>
                </span>
              );
            })}
            <span className="rowname" aria-hidden="true">{row.row}</span>
          </div>
        </Fragment>
      ))}
    </div>
  );
}
