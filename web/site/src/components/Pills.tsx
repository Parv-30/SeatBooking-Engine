import { motion } from "motion/react";
import "./Pills.css";

interface Props {
  label: string;
  /** Names the sliding pill; unique on a page. */
  id: string;
  options: readonly { value: string; label: string }[];
  value: string;
  onChange(value: string): void;
}

/** One choice of a few: the ink pill slides to it. */
export function Pills({ label, id, options, value, onChange }: Props) {
  return (
    <div className="pills" role="group" aria-label={label}>
      {options.map((option) => (
        <button key={option.value} type="button" aria-pressed={option.value === value}
          onClick={() => onChange(option.value)}>
          {option.value === value && (
            <motion.span layoutId={id} className="pill-ink" transition={{ type: "spring", stiffness: 380, damping: 28 }} />
          )}
          <span>{option.label}</span>
        </button>
      ))}
    </div>
  );
}
