package com.ledger.ledgerservice.security;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/** Registers {@link CallerContextResolver} so controllers can declare a CallerContext parameter. */
@Configuration
public class CallerContextWebConfig implements WebMvcConfigurer {

    private final CallerContextResolver callerContextResolver;

    public CallerContextWebConfig(CallerContextResolver callerContextResolver) {
        this.callerContextResolver = callerContextResolver;
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(callerContextResolver);
    }
}
