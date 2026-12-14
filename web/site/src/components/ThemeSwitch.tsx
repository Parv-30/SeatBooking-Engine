import { type MouseEvent, useState } from "react";
import { flushSync } from "react-dom";

type Theme = "light" | "dark";

const current = (): Theme => {
  const set = document.documentElement.dataset.theme;
  if (set === "light" || set === "dark") return set;
  return matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light";
};

export function ThemeSwitch() {
  const [theme, setTheme] = useState<Theme>(current);
  const next: Theme = theme === "dark" ? "light" : "dark";

  const apply = () => {
    document.documentElement.dataset.theme = next;
    try { localStorage.setItem("seatflow.theme", next); } catch { /* private window */ }
    setTheme(next);
  };

  // The new theme opens as a circle from the button.
  const toggle = (e: MouseEvent<HTMLButtonElement>) => {
    const root = document.documentElement;
    if (!document.startViewTransition || matchMedia("(prefers-reduced-motion: reduce)").matches) return apply();
    const box = e.currentTarget.getBoundingClientRect();
    const x = box.left + box.width / 2;
    const y = box.top + box.height / 2;
    const radius = Math.hypot(Math.max(x, innerWidth - x), Math.max(y, innerHeight - y));
    root.classList.add("theme-switching");
    const transition = document.startViewTransition(() => flushSync(apply));
    void transition.ready.then(() => {
      root.animate(
        { clipPath: [`circle(0px at ${x}px ${y}px)`, `circle(${radius}px at ${x}px ${y}px)`] },
        { duration: 650, easing: "cubic-bezier(.4,0,.2,1)", pseudoElement: "::view-transition-new(root)" },
      );
    }).catch(() => {});
    void transition.finished.finally(() => root.classList.remove("theme-switching"));
  };

  return (
    <button type="button" className="theme-switch" onClick={toggle} aria-label={`Use ${next} theme`}>
      <span className="theme-dot" data-next={next} aria-hidden="true" />
      {next === "dark" ? "Dark" : "Light"}
    </button>
  );
}
