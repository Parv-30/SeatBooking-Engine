import { useEffect, useState } from "react";
import { FALLBACK, type PosterPalette, paletteFromImage } from "./palette";
import { posterArt } from "./posterArt";

const broken = new Set<string>();
const palettes = new Map<string, PosterPalette>();

interface Pictured { title: string; posterUrl?: string | null }

/** The film's own poster, or drawn art when it has none or it fails to load. */
export function usePosterSrc(movie: Pictured): [src: string, onError: () => void] {
  const [, setFailures] = useState(0);
  const real = movie.posterUrl && !broken.has(movie.posterUrl) ? movie.posterUrl : null;
  return [
    real ?? posterArt(movie.title),
    () => {
      if (real) {
        broken.add(real);
        setFailures((n) => n + 1);
      }
    },
  ];
}

export function usePalette(src: string): PosterPalette {
  const [, setLoaded] = useState(0);
  useEffect(() => {
    if (palettes.has(src)) return;
    let live = true;
    void paletteFromImage(src).then((palette) => {
      palettes.set(src, palette);
      if (live) setLoaded((n) => n + 1);
    });
    return () => { live = false; };
  }, [src]);
  return palettes.get(src) ?? FALLBACK;
}
