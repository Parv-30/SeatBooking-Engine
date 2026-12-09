package dev.seatflow.payment.provider;

/** What both answer types say when the provider's answer is not a clean one; lets one call path log and count them. */
interface Uncertainty {

    String code();

    boolean alert();
}
