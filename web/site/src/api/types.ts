export type Tier = "PREMIUM" | "GOLD" | "SILVER";
export type SeatState = "AVAILABLE" | "HELD" | "RESERVED" | "CONFIRMED";

export interface Movie {
  movieId: string; title: string; overview: string; language: string; genres: string[];
  runtimeMinutes: number | null; releaseDate: string | null; posterUrl: string | null;
}
export interface Show {
  showId: string; showVersion: number; movieId: string; movieTitle: string; venueId: string;
  venueName: string; city: string; venueTz: string; screenName: string; startsAt: string; hot: boolean;
  currency: string; minPricePaise: number; maxPricePaise: number; posterUrl?: string | null;
}
export interface SeatDef { seatId: string; row: string; number: number; tier: Tier }
export interface ShowDetail {
  show: Show; prices: Record<Tier, number>; seats: SeatDef[]; attribution: string | null; cancelled?: boolean;
}
export interface Page<T> { items: T[]; page: number; size: number; hasMore: boolean; attribution: string | null }
