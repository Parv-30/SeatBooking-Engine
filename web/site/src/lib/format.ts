const languages = new Intl.DisplayNames(["en"], { type: "language" });
export const languageName = (code: string) => languages.of(code) ?? code;

const make = (zone: string, options: Intl.DateTimeFormatOptions) =>
  new Intl.DateTimeFormat("en-IN", { timeZone: zone, ...options });

export const timeOfDay = (iso: string, zone: string) =>
  make(zone, { hour: "numeric", minute: "2-digit" }).format(new Date(iso));

export const dayName = (iso: string, zone: string) =>
  make(zone, { weekday: "long", day: "numeric", month: "long" }).format(new Date(iso));

/** "Today", "Tomorrow" or the weekday, seen from the venue. */
export function relativeDay(iso: string, zone: string): string {
  const day = (date: Date) => new Intl.DateTimeFormat("en-CA", { timeZone: zone }).format(date);
  if (day(new Date(iso)) === day(new Date())) return "Today";
  if (day(new Date(iso)) === day(new Date(Date.now() + 86_400_000))) return "Tomorrow";
  return make(zone, { weekday: "long" }).format(new Date(iso));
}

/** "Tomorrow, Tuesday, 15 December"; further out just the dated day, which already names the weekday. */
export function longDay(iso: string, zone: string): string {
  const near = relativeDay(iso, zone);
  return near === "Today" || near === "Tomorrow" ? `${near}, ${dayName(iso, zone)}` : dayName(iso, zone);
}
