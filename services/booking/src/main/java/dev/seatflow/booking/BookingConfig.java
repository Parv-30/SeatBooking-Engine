package dev.seatflow.booking;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** {@code @EnableScheduling} drives the saga sweep (its own switch: {@code booking.saga.sweep.enabled}). */
@Configuration
@EnableScheduling
class BookingConfig {

    /** The one clock for time-based decisions, so a test can drive them. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
