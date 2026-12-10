package dev.seatflow.notification;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** {@code @EnableScheduling} drives the {@link SendWorker}. */
@Configuration
@EnableScheduling
class NotificationConfig {
}
