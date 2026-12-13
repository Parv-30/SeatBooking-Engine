export interface PosterPalette { a: string; b: string }
export type Rgb = readonly [number, number, number];

export const FALLBACK: PosterPalette = { a: "#ff5436", b: "#66c7ff" };
const INK: Rgb = [21, 19, 17];

export const hexToRgb = (hex: string): Rgb =>
  [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16)) as unknown as Rgb;

function toHsl([r, g, b]: Rgb): [number, number, number] {
  const [x, y, z] = [r / 255, g / 255, b / 255];
  const max = Math.max(x, y, z), min = Math.min(x, y, z), d = max - min, l = (max + min) / 2;
  if (d === 0) return [0, 0, l];
  const h = max === x ? ((y - z) / d + 6) % 6 : max === y ? (z - x) / d + 2 : (x - y) / d + 4;
  return [h * 60, d / (1 - Math.abs(2 * l - 1)), l];
}

function fromHsl(h: number, s: number, l: number): Rgb {
  const f = (n: number) => {
    const k = (n + h / 30) % 12;
    return Math.round(255 * (l - s * Math.min(l, 1 - l) * Math.max(-1, Math.min(k - 3, 9 - k, 1))));
  };
  return [f(0), f(8), f(4)];
}

const hex = (rgb: Rgb) => "#" + rgb.map((v) => v.toString(16).padStart(2, "0")).join("");
export const hueOf = (colour: string) => toHsl(hexToRgb(colour))[0];

function luminance(rgb: Rgb): number {
  const [r, g, b] = rgb.map((v) => {
    const c = v / 255;
    return c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

export function contrast(a: Rgb, b: Rgb): number {
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x);
  return (hi + 0.05) / (lo + 0.05);
}

const noViolet = (h: number) => (h > 245 && h < 325 ? (h < 285 ? 225 : 340) : h);

/** A fill that ink text can sit on. */
function fill(h: number, s: number): string {
  let l = 0.55;
  while (contrast(fromHsl(h, s, l), INK) < 4.5 && l < 0.9) l += 0.02;
  return hex(fromHsl(h, s, l));
}

export function extractPalette(pixels: Uint8ClampedArray): PosterPalette {
  const bins = Array.from({ length: 24 }, () => ({ weight: 0, hue: 0, sat: 0 }));
  for (let i = 0; i < pixels.length; i += 16) {
    if (pixels[i + 3] < 128) continue;
    const [h, s, l] = toHsl([pixels[i], pixels[i + 1], pixels[i + 2]]);
    if (s < 0.25 || l < 0.12 || l > 0.92) continue;
    const bin = bins[Math.floor(h / 15) % 24];
    bin.weight += s; bin.hue += h * s; bin.sat += s * s;
  }
  const ranked = bins.filter((b) => b.weight > 0).sort((x, y) => y.weight - x.weight)
    .map((b) => ({ h: b.hue / b.weight, s: Math.max(0.65, b.sat / b.weight) }));
  if (ranked.length === 0) return FALLBACK;
  const [first] = ranked;
  const distance = (h: number) => Math.min(Math.abs(h - first.h), 360 - Math.abs(h - first.h));
  const second = ranked.find((c) => distance(c.h) >= 60) ?? { h: (first.h + 150) % 360, s: first.s };
  return { a: fill(noViolet(first.h), first.s), b: fill(noViolet(second.h), second.s) };
}

/** Needs the image host to allow cross-origin reads; anything else gives the fallback. */
export function paletteFromImage(url: string): Promise<PosterPalette> {
  return new Promise((resolve) => {
    const image = new Image();
    image.crossOrigin = "anonymous";
    image.onload = () => {
      const canvas = document.createElement("canvas");
      canvas.width = 80; canvas.height = 120;
      const ctx = canvas.getContext("2d", { willReadFrequently: true })!;
      ctx.drawImage(image, 0, 0, 80, 120);
      resolve(extractPalette(ctx.getImageData(0, 0, 80, 120).data));
    };
    image.onerror = () => resolve(FALLBACK);
    image.src = url;
  });
}
