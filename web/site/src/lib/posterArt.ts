/* Drawn posters for movies without artwork: flat geometry plus the title. No violet. */

type Ctx = CanvasRenderingContext2D;
type Colours = readonly [bg: string, one: string, two: string, type: string];

const INK = "#151311";
const PAPER = "#fcfaf5";
const W = 500;
const H = 750;

function hash(text: string): number {
  let h = 2166136261;
  for (const c of text) h = Math.imul(h ^ c.codePointAt(0)!, 16777619);
  return h >>> 0;
}

function pill(ctx: Ctx, x: number, y: number, w: number, h: number, radii: number | number[], fill: string) {
  ctx.fillStyle = fill;
  ctx.beginPath();
  ctx.roundRect(x, y, w, h, radii);
  ctx.fill();
}

function disc(ctx: Ctx, x: number, y: number, r: number, fill: string, from = 0, to = Math.PI * 2) {
  ctx.fillStyle = fill;
  ctx.beginPath();
  ctx.moveTo(x, y);
  ctx.arc(x, y, r, from, to);
  ctx.fill();
}

function title(ctx: Ctx, text: string, colour: string, at: "top" | "bottom") {
  const words = text.toUpperCase().split(" ");
  ctx.fontStretch = "condensed";
  let size = 104;
  const fits = () => {
    ctx.font = `800 ${size}px 'Bricolage Grotesque Variable', system-ui`;
    return words.every((word) => ctx.measureText(word).width <= W - 68);
  };
  while (!fits() && size > 36) size -= 4;
  const wrap = () => {
    const lines: string[] = [];
    for (const word of words) {
      const last = lines.at(-1);
      if (last && ctx.measureText(`${last} ${word}`).width <= W - 68) lines[lines.length - 1] = `${last} ${word}`;
      else lines.push(word);
    }
    return lines;
  };
  let lines = wrap();
  // a long title gets smaller rather than covering the whole poster
  while (lines.length > 3 && size > 48) {
    size -= 4;
    fits();
    lines = wrap();
  }
  const step = size * 0.9;
  ctx.fillStyle = colour;
  const start = at === "top" ? 34 + size * 0.76 : H - 40 - step * (lines.length - 1);
  lines.forEach((line, i) => ctx.fillText(line, 32, start + i * step));
}

type Art = (ctx: Ctx, c: Colours, seed: number, name: string) => void;

const ARTS: Art[] = [
  // signal: rings thrown from a corner
  (ctx, [bg, one, two, type], _seed, name) => {
    pill(ctx, 0, 0, W, H, 0, bg);
    for (let i = 7; i >= 1; i--) disc(ctx, 420, 170, i * 68, i % 2 ? one : bg);
    disc(ctx, 420, 170, 44, two);
    pill(ctx, -20, 480, 540, 290, [0, 150, 0, 0], two);
    title(ctx, name, type, "bottom");
  },
  // sunrise: stacked half discs
  (ctx, [bg, one, two, type], _seed, name) => {
    pill(ctx, 0, 0, W, H, 0, bg);
    [310, 235, 160, 85].forEach((r, i) => disc(ctx, 250, 750, r * 1.15, i % 2 ? two : one, Math.PI, 0));
    disc(ctx, 375, 310, 62, two);
    title(ctx, name, type, "top");
  },
  // blocks: leaves and pills
  (ctx, [bg, one, two, type], _seed, name) => {
    pill(ctx, 0, 0, W, H, 0, bg);
    pill(ctx, 30, 30, 260, 300, [130, 12, 130, 12], one);
    pill(ctx, 306, 30, 164, 164, 82, two);
    pill(ctx, 306, 210, 164, 250, [12, 82, 12, 82], one);
    pill(ctx, 30, 346, 260, 114, 57, two);
    title(ctx, name, type, "bottom");
  },
  // diagonal: wide tilted bands
  (ctx, [bg, one, two, type], _seed, name) => {
    pill(ctx, 0, 0, W, H, 0, bg);
    ctx.save();
    ctx.translate(250, 260);
    ctx.rotate(-0.62);
    for (let i = -4; i <= 4; i++) pill(ctx, -520, i * 104, 1040, 62, 31, i % 2 ? one : two);
    ctx.restore();
    pill(ctx, -20, 450, 540, 320, [150, 24, 0, 0], bg);
    title(ctx, name, type, "bottom");
  },
  // orbit: one planet, one ring
  (ctx, [bg, one, two, type], seed, name) => {
    pill(ctx, 0, 0, W, H, 0, bg);
    disc(ctx, 250, 500, 172, one);
    disc(ctx, 250, 500, 172, two, Math.PI * 0.1, Math.PI * 1.05);
    ctx.strokeStyle = type;
    ctx.lineWidth = 12;
    ctx.beginPath();
    ctx.ellipse(250, 500, 262, 72, -0.36, 0, Math.PI * 2);
    ctx.stroke();
    disc(ctx, 80 + (seed % 90), 320, 28, two);
    title(ctx, name, type, "top");
  },
  // arches
  (ctx, [bg, one, two, type], _seed, name) => {
    pill(ctx, 0, 0, W, H, 0, bg);
    pill(ctx, 40, 50, 420, 520, [210, 210, 0, 0], one);
    pill(ctx, 100, 140, 300, 430, [150, 150, 0, 0], two);
    pill(ctx, 160, 230, 180, 340, [90, 90, 0, 0], bg);
    disc(ctx, 250, 330, 46, type);
    pill(ctx, 0, 540, W, 210, 0, bg);
    title(ctx, name, type, "bottom");
  },
  // quarters: a tiled grid of quarter circles
  (ctx, [bg, one, two, type], seed, name) => {
    pill(ctx, 0, 0, W, H, 0, bg);
    const size = 125;
    for (let row = 0; row < 4; row++) {
      for (let col = 0; col < 4; col++) {
        const pick = (seed >>> ((row * 4 + col) * 2)) & 3;
        const corner = [[0, 0], [1, 0], [1, 1], [0, 1]][pick];
        const x = col * size, y = row * size;
        disc(ctx, x + corner[0] * size, y + corner[1] * size, size, (row + col) % 3 === 0 ? two : one,
          pick * (Math.PI / 2), (pick + 1) * (Math.PI / 2));
      }
    }
    pill(ctx, 0, 500, W, 250, 0, bg);
    title(ctx, name, type, "bottom");
  },
  // wake: rolling waves under a low moon
  (ctx, [bg, one, two, type], _seed, name) => {
    pill(ctx, 0, 0, W, H, 0, bg);
    disc(ctx, 340, 390, 120, two);
    for (let band = 0; band < 5; band++) {
      const y = 430 + band * 68;
      ctx.fillStyle = band % 2 ? two : one;
      ctx.beginPath();
      ctx.moveTo(0, y);
      for (let x = 0; x < W; x += 125) ctx.quadraticCurveTo(x + 62, y + (((x / 125 + band) % 2) ? 58 : -58), x + 125, y);
      ctx.lineTo(W, H);
      ctx.lineTo(0, H);
      ctx.fill();
    }
    title(ctx, name, type, "top");
  },
];

const COLOURS: Colours[] = [
  ["#151311", "#ff5436", "#c8f23c", PAPER],
  ["#0d5c63", "#ffb400", "#ff5436", PAPER],
  ["#ffcf33", "#e8416b", "#1f4fd1", INK],
  ["#1f4fd1", "#66c7ff", "#ff7a45", PAPER],
  ["#10233f", "#66c7ff", "#ffcf33", PAPER],
  ["#e63b2e", "#ffb4a2", "#151311", PAPER],
  ["#f4ead5", "#0f7a55", "#ff5436", INK],
  ["#c8f23c", "#0d5c63", "#151311", INK],
];

/** Hand-picked pairings for the sample catalogue so no two neighbours look alike. */
const CURATED: Record<string, [art: number, colours: number]> = {
  "The Last Signal": [0, 0],
  "Monsoon Tickets": [1, 3],
  "Salt and Orbit": [4, 2],
  "Harbour Lights": [5, 4],
  "Paper Tigers of Pune": [3, 5],
  "The Ninth Row": [6, 6],
  "Kaveri Run": [7, 1],
  "Grandmother's Algorithm": [2, 7],
};

const drawn = new Map<string, string>();

/** A typographic poster as a data URL, the same for the same title. */
export function posterArt(name: string): string {
  const known = drawn.get(name);
  if (known) return known;
  const seed = hash(name);
  const [art, colours] = CURATED[name] ?? [seed % ARTS.length, (seed >>> 8) % COLOURS.length];
  const canvas = document.createElement("canvas");
  canvas.width = W; canvas.height = H;
  const ctx = canvas.getContext("2d")!;
  ARTS[art](ctx, COLOURS[colours], seed, name);
  const url = canvas.toDataURL("image/png");
  drawn.set(name, url);
  return url;
}
