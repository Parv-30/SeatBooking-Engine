/* The rules of PolicyService.parseSlabs, to explain a mistake before sending. The service stays the authority. */
export interface Slab { minSeconds: number; inclusive: boolean; percent: number }
export interface Row { hours: string; inclusive: boolean; percent: string }

export const toRows = (slabs: Slab[]): Row[] =>
  slabs.map((s) => ({ hours: String(s.minSeconds / 3600), inclusive: s.inclusive, percent: String(s.percent) }));

export function toSlabs(rows: Row[]): Slab[] | null {
  const slabs: Slab[] = [];
  for (const row of rows) {
    const minSeconds = Math.round(Number(row.hours) * 3600);
    const percent = Number(row.percent);
    const before = slabs.at(-1);
    if (row.hours.trim() === "" || row.percent.trim() === "" || !Number.isSafeInteger(minSeconds) || minSeconds < 0
      || !Number.isInteger(percent) || percent < 0 || percent > 100
      || (before && (minSeconds >= before.minSeconds || percent > before.percent))) return null;
    slabs.push({ minSeconds, inclusive: row.inclusive, percent });
  }
  const last = slabs.at(-1);
  return !last || slabs.length > 32 || (last.minSeconds === 0 && last.percent > 0) ? null : slabs;
}
