package dev.seatflow.booking.pricing;

/**
 * The port to the show catalog's pricing view: {@link CatalogShowPricing} calls
 * {@code GET /internal/v1/shows/{showId}/pricing}; {@link FixtureShowPricing} reads a file in tests.
 */
public interface ShowPricingPort {

    /**
     * @throws dev.seatflow.platform.admin.ApiException 404 {@code SHOW_NOT_FOUND} when the show is unknown, 503
     *     {@code PRICING_UNAVAILABLE} when no price can be had
     */
    ShowPricing get(String showId);
}
