package dev.seatflow.platform.security;

import dev.seatflow.platform.web.CorrelationFilter;
import dev.seatflow.platform.web.ErrorBody;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * Every service validates tokens itself (project-rules.md invariant 12): RS256 or ES256, issuer, audience,
 * expiry. Default rules: health and the Prometheus metrics (counts only, loopback ports) are open,
 * {@code /internal/**} needs the {@code service} role, {@code /admin/**} needs {@code admin}, everything else
 * needs a token. Services add {@link AccessRule} beans, which only narrow, and may not add filter chains of their own. A
 * {@link PublicRead} bean is the one opt-in that lets anonymous {@code GET} and {@code HEAD} through. A refused
 * admin request is passed to the {@link AdminDenialAudit} beans.
 */
@AutoConfiguration(beforeName = {
    "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration",
    "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
    "org.springframework.boot.security.oauth2.server.resource.autoconfigure.servlet.OAuth2ResourceServerAutoConfiguration"
})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableWebSecurity
@EnableConfigurationProperties(SecurityProperties.class)
public class ResourceServerAutoConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(ResourceServerAutoConfiguration.class);

    @Bean
    JwtDecoder jwtDecoder(SecurityProperties properties) {
        properties.check();
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSource(SigningKeys.from(properties.jwksUrl()))
                .jwsAlgorithms(algorithms -> {
                    algorithms.add(SignatureAlgorithm.RS256);
                    algorithms.add(SignatureAlgorithm.ES256);
                })
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(properties.issuer()),
                // The default timestamp check accepts a token without an expiry.
                new JwtClaimValidator<Instant>("exp", exp -> exp != null),
                new JwtClaimValidator<List<String>>("aud",
                        audience -> audience != null && audience.contains(properties.audience())),
                new JwtClaimValidator<String>("sub", sub -> sub != null && !sub.isBlank())));
        return decoder;
    }

    @Bean
    SecurityFilterChain platformSecurityFilterChain(HttpSecurity http, JwtDecoder decoder,
            ObjectProvider<AccessRule> rules, ObjectProvider<SignedEndpoint> signedEndpoints,
            ObjectProvider<AdminDenialAudit> denialAudits, ObjectProvider<PublicRead> publicReads) throws Exception {
        List<SignedEndpoint> signed = signedEndpoints.orderedStream().toList();
        if (signed.size() > 1) {
            throw new IllegalStateException("a service may register only one signed endpoint");
        }
        var paths = PathPatternRequestMatcher.withDefaults();
        SignedEndpoint endpoint = signed.isEmpty() ? null : signed.get(0);
        RequestMatcher exempt = endpoint == null
                ? request -> false
                : paths.matcher(endpoint.method(), endpoint.path());

        var converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(ResourceServerAutoConfiguration::realmRoles);
        AuthenticationEntryPoint unauthorized = (request, response, error) -> {
            response.setHeader("WWW-Authenticate", "Bearer");
            ErrorBody.write(response, 401, "UNAUTHORIZED", "missing or invalid token");
        };
        RequestMatcher admin = paths.matcher("/admin/**");
        List<AdminDenialAudit> audits = denialAudits.orderedStream().toList();
        AccessDeniedHandler forbidden = (request, response, error) -> {
            if (admin.matches(request)) {
                report(audits, request);
            }
            ErrorBody.write(response, 403, "FORBIDDEN", "access denied");
        };

        http.csrf(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .oauth2ResourceServer(server -> server
                        .jwt(jwt -> jwt.decoder(decoder).jwtAuthenticationConverter(converter))
                        .authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler(forbidden))
                .exceptionHandling(e -> e.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
                .authorizeHttpRequests(a -> a.anyRequest()
                        .access(authorization(paths, exempt, rules.orderedStream().toList(),
                                publicReads.orderedStream().toList())));
        if (endpoint != null) {
            http.addFilterBefore(new SignatureFilter(endpoint, exempt), AuthorizationFilter.class);
        }
        return http.build();
    }

    /** Tells the audit beans about a refused admin request; nothing they do changes the response. */
    private static void report(List<AdminDenialAudit> audits, HttpServletRequest request) {
        if (audits.isEmpty()
                || !(SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken token)) {
            return;
        }
        Set<String> roles = token.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority.startsWith("ROLE_"))
                .map(authority -> authority.substring("ROLE_".length()))
                .collect(Collectors.toUnmodifiableSet());
        var denial = new AdminDenial(token.getToken().getSubject(), roles, request.getMethod(),
                request.getRequestURI().substring(request.getContextPath().length()),
                MDC.get(CorrelationFilter.CORRELATION_ID));
        for (AdminDenialAudit audit : audits) {
            try {
                audit.denied(denial);
            } catch (RuntimeException | Error e) {
                LOG.atError()
                        .addKeyValue("exceptionType", e.getClass().getName())
                        .log("denied admin request was not audited");
            }
        }
    }

    private record Matched(RequestMatcher matcher, AccessRule rule) {}

    private static AuthorizationManager<RequestAuthorizationContext> authorization(
            PathPatternRequestMatcher.Builder paths, RequestMatcher exempt, List<AccessRule> rules,
            List<PublicRead> publicReads) {
        RequestMatcher health = paths.matcher(HttpMethod.GET, "/actuator/health");
        RequestMatcher healthGroups = paths.matcher(HttpMethod.GET, "/actuator/health/**");
        RequestMatcher metrics = paths.matcher(HttpMethod.GET, "/actuator/prometheus");
        RequestMatcher internal = paths.matcher("/internal/**");
        RequestMatcher admin = paths.matcher("/admin/**");
        List<Matched> narrowing = rules.stream()
                .map(rule -> new Matched(ruleMatcher(paths, rule), rule))
                .toList();
        List<RequestMatcher> open = publicReads.stream()
                .flatMap(read -> Stream.<RequestMatcher>of(paths.matcher(HttpMethod.GET, read.path()),
                        paths.matcher(HttpMethod.HEAD, read.path())))
                .toList();
        return (authentication, context) -> {
            var request = context.getRequest();
            if (request.getDispatcherType() == jakarta.servlet.DispatcherType.ERROR
                    || health.matches(request) || healthGroups.matches(request) || metrics.matches(request)
                    || exempt.matches(request)) {
                return new AuthorizationDecision(true);
            }
            // Public reads never override an access rule: rules only narrow.
            if (open.stream().anyMatch(m -> m.matches(request))
                    && narrowing.stream().noneMatch(m -> m.matcher().matches(request))) {
                return new AuthorizationDecision(true);
            }
            Authentication caller = authentication.get();
            if (!(caller instanceof JwtAuthenticationToken token) || !token.isAuthenticated()) {
                return new AuthorizationDecision(false);
            }
            boolean allowed = (!internal.matches(request) || hasRole(token, "service"))
                    && (!admin.matches(request) || hasRole(token, "admin"));
            for (Matched matched : narrowing) {
                if (allowed && matched.matcher().matches(request)) {
                    allowed = satisfies(token, matched.rule());
                }
            }
            return new AuthorizationDecision(allowed);
        };
    }

    private static RequestMatcher ruleMatcher(PathPatternRequestMatcher.Builder paths, AccessRule rule) {
        if (rule.method() == null) {
            return paths.matcher(rule.path());
        }
        RequestMatcher declared = paths.matcher(rule.method(), rule.path());
        if (!HttpMethod.GET.equals(rule.method())) {
            return declared;
        }
        // Spring MVC answers HEAD with the GET handler.
        RequestMatcher head = paths.matcher(HttpMethod.HEAD, rule.path());
        return request -> declared.matches(request) || head.matches(request);
    }

    /**
     * The platform chain is the only one: another chain, or web.ignoring(), could widen the rules.
     * Nothing needs one, because the signed webhook is handled inside this chain.
     */
    @Bean
    SmartInitializingSingleton onlyThePlatformSecurityChain(ListableBeanFactory beans) {
        return () -> {
            List<String> others = new ArrayList<>(List.of(beans.getBeanNamesForType(SecurityFilterChain.class)));
            others.remove("platformSecurityFilterChain");
            others.addAll(List.of(beans.getBeanNamesForType(WebSecurityCustomizer.class)));
            if (!others.isEmpty()) {
                throw new IllegalStateException("a service may not declare its own SecurityFilterChain or "
                        + "WebSecurityCustomizer (use AccessRule or SignedEndpoint): " + others);
            }
        };
    }

    private static boolean satisfies(JwtAuthenticationToken token, AccessRule rule) {
        boolean role = rule.roles().isEmpty() || rule.roles().stream().anyMatch(r -> hasRole(token, r));
        String caller = token.getToken().getClaimAsString("azp");
        return role && (rule.callers().isEmpty() || (caller != null && rule.callers().contains(caller)));
    }

    private static boolean hasRole(Authentication caller, String role) {
        return caller.getAuthorities().stream().anyMatch(a -> ("ROLE_" + role).equals(a.getAuthority()));
    }

    private static java.util.Collection<GrantedAuthority> realmRoles(Jwt jwt) {
        if (jwt.getClaims().get("realm_access") instanceof Map<?, ?> access
                && access.get("roles") instanceof List<?> roles) {
            return roles.stream()
                    .filter(String.class::isInstance)
                    .<GrantedAuthority>map(role -> new SimpleGrantedAuthority("ROLE_" + role))
                    .toList();
        }
        return List.of();
    }
}
