package dev.seatflow.booking;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class BookingConfig {

    /** The one clock for time-based decisions, so a test can drive them. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
