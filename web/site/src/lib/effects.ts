/* One-off flourishes drawn over the page. Each removes itself and none run under reduced motion. */

const still = () => matchMedia("(prefers-reduced-motion: reduce)").matches;

function piece(box: { left: number; top: number; width: number; height: number }, style: Partial<CSSStyleDeclaration>) {
  const node = document.createElement("i");
  node.setAttribute("aria-hidden", "true");
  Object.assign(node.style, {
    position: "fixed", left: `${box.left}px`, top: `${box.top}px`, width: `${box.width}px`, height: `${box.height}px`,
    pointerEvents: "none", zIndex: "30", ...style,
  });
  document.body.append(node);
  return node;
}

/** A copy of the chosen seat arcs across to the list: this one is now in your order. */
export function flyTo(seat: HTMLElement, list: HTMLElement) {
  if (still()) return;
  const from = seat.getBoundingClientRect();
  const to = list.getBoundingClientRect();
  const look = getComputedStyle(seat);
  const node = piece(from, {
    background: look.backgroundColor, borderRadius: look.borderRadius, border: "2px solid var(--ink)",
  });
  const dx = to.left + 20 - from.left;
  const dy = to.bottom - from.top;
  void node.animate(
    [
      { transform: "translate(0, 0) rotate(0) scale(1)" },
      { transform: `translate(${dx * 0.45}px, ${Math.min(dy, 0) - 90}px) rotate(200deg) scale(1.7)`, offset: 0.45 },
      { transform: `translate(${dx}px, ${dy}px) rotate(360deg) scale(0.6)`, opacity: 0.2 },
    ],
    { duration: 620, easing: "cubic-bezier(.4,0,.2,1)" },
  ).finished.then(() => node.remove());
}

const SHAPES = [
  { background: "var(--tomato)", borderRadius: "14px 2px" },
  { background: "var(--lime)", borderRadius: "50%" },
  { background: "var(--sky)", borderRadius: "10px 10px 0 0" },
  { background: "var(--sun)", borderRadius: "3px" },
];

/** Shapes scatter from the button when the seats become yours. */
export function burst(origin: HTMLElement) {
  if (still()) return;
  const box = origin.getBoundingClientRect();
  for (let i = 0; i < 26; i++) {
    const size = 9 + Math.random() * 13;
    const node = piece(
      { left: box.left + box.width / 2 - size / 2, top: box.top + box.height / 2 - size / 2, width: size, height: size },
      SHAPES[i % SHAPES.length],
    );
    const angle = (i / 26) * Math.PI * 2 + Math.random() * 0.4;
    const reach = 90 + Math.random() * 150;
    const x = Math.cos(angle) * reach;
    const y = Math.sin(angle) * reach - 60;
    void node.animate(
      [
        { transform: "translate(0, 0) scale(0.4)", opacity: 1 },
        { transform: `translate(${x}px, ${y}px) rotate(${x * 2}deg) scale(1)`, opacity: 1, offset: 0.6 },
        { transform: `translate(${x * 1.15}px, ${y + 130}px) rotate(${x * 3}deg) scale(0.3)`, opacity: 0 },
      ],
      { duration: 1100, easing: "cubic-bezier(.2,.8,.4,1)" },
    ).finished.then(() => node.remove());
  }
}
