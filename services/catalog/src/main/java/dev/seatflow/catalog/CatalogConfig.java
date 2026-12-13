package dev.seatflow.catalog;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
class CatalogConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
