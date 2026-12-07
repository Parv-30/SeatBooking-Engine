package com.ledger.gatewaysimulator.card;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Arrays;

/**
 * CORS for tokenization only: an explicit origin list, no wildcard, no credentials. It is not a
 * defence against non-browser callers; the rate limit and test-only keys are.
 */
@Configuration
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
class CorsConfig implements WebMvcConfigurer {

    private final String[] origins;

    CorsConfig(@Value("${sim.cors.allowed-origins:}") String origins) {
        this.origins = Arrays.stream(origins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toArray(String[]::new);
        if (Arrays.stream(this.origins).anyMatch(origin -> origin.contains("*"))) {
            throw new IllegalStateException("sim.cors.allowed-origins must list origins, not wildcards");
        }
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping(TokenController.PATH)
                .allowedOrigins(origins)
                .allowedMethods("POST")
                .allowedHeaders(HttpHeaders.AUTHORIZATION, HttpHeaders.CONTENT_TYPE)
                .allowCredentials(false)
                .maxAge(600);
    }
}
