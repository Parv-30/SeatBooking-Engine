package dev.seatflow.booking.ticket;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Reads the key ring once at startup: a missing or unreadable ring stops the service with a clear message. */
@Configuration
class TicketConfig {

    @Bean
    TicketKeyRing ticketKeyRing(@Value("${booking.ticket.keys-json-b64:}") String keysJsonB64) {
        return TicketKeyRing.parse(keysJsonB64);
    }
}
