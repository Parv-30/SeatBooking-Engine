/** `local` is a datetime-local value meant as the venue's wall clock. */
export function zonedIso(local: string, zone: string): string {
  const asUtc = Date.parse(`${local}:00Z`);
  const parts = Object.fromEntries(new Intl.DateTimeFormat("en-CA", {
    timeZone: zone, hourCycle: "h23", year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit",
  }).formatToParts(asUtc).map((p) => [p.type, p.value]));
  const shown = Date.parse(`${parts.year}-${parts.month}-${parts.day}T${parts.hour}:${parts.minute}:00Z`);
  return new Date(asUtc - (shown - asUtc)).toISOString();
}

export function toPaise(rupees: string): number | null {
  return /^\d{1,6}(\.\d{1,2})?$/.test(rupees) ? Math.round(Number(rupees) * 100) : null;
}
