package dev.seatflow.platform.security;

import java.time.Clock;
import java.time.Duration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/** Present only in a service that sets {@code seatflow.security.client.token-url}. */
@AutoConfiguration
@ConditionalOnProperty("seatflow.security.client.token-url")
@EnableConfigurationProperties(ServiceClientProperties.class)
public class ServiceTokenAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    ServiceTokenProvider serviceTokenProvider(ServiceClientProperties client) {
        return new ServiceTokenProvider(client.tokenUrl(), client.clientId(), client.clientSecret(),
                Duration.ofSeconds(2), Duration.ofSeconds(3), Clock.systemUTC());
    }
}
