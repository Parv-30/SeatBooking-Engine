import { type CSSProperties, useEffect, useState } from "react";
import { RollingNumber } from "./RollingNumber";
import "./Countdown.css";

/** Whole seconds until `until`, kept current. */
export function useSecondsLeft(until: number) {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 250);
    return () => clearInterval(timer);
  }, []);
  return Math.max(0, Math.ceil((until - now) / 1000));
}

interface Props {
  until: number;
  /** How long a full ring stands for. */
  total: number;
  label: string;
  onDone(): void;
}

export function Countdown({ until, total, label, onDone }: Props) {
  const seconds = useSecondsLeft(until);
  useEffect(() => { if (seconds === 0) onDone(); }, [seconds, onDone]);
  return (
    <div className="countdown" style={{ "--left": Math.min(1, (seconds * 1000) / total) } as CSSProperties}>
      <span className="ring" aria-hidden="true" />
      <RollingNumber text={`${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}`} />
      <span className="countdown-label">{label}</span>
    </div>
  );
}
