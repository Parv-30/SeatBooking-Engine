package dev.seatflow.booking.pricing;

/**
 * The port to the show catalog's pricing view. Sub-project 3 uses {@link FixtureShowPricing}; sub-project 5 implements
 * {@code GET /internal/v1/shows/{showId}/pricing} with the same shape.
 */
public interface ShowPricingPort {

    /** @throws dev.seatflow.platform.admin.ApiException 404 {@code SHOW_NOT_FOUND} when the show is unknown */
    ShowPricing get(String showId);
}
