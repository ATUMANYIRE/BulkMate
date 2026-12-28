package com.bulkmate.identity;

import com.bulkmate.common.api.ApiError;
import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.common.ratelimit.RateLimitFilter;
import com.bulkmate.common.ratelimit.RateLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {
    private final BulkMateProperties props;
    private final ObjectMapper mapper;

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(props.security().bcryptStrength());
    }

    @Bean
    SecurityFilterChain api(HttpSecurity http, JwtDecoder decoder, UserJwtAuthenticationConverter converter, RateLimiter limiter) throws Exception {
        AuthenticationEntryPoint unauthorized = (req, res, ex) -> write(res, 401, "UNAUTHORIZED", "Authentication required", req.getRequestURI());
        AccessDeniedHandler forbidden = (req, res, ex) -> write(res, 403, "FORBIDDEN", "You do not have permission to perform this action", req.getRequestURI());
        http.csrf(AbstractHttpConfigurer::disable)                       // stateless bearer-token API, no cookies
                .cors(c -> c.configurationSource(corsSource()))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(h -> h.referrerPolicy(r -> r.policy(org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        // the API serves JSON only: nothing in an /api response may load or be framed (Swagger UI lives outside /api and keeps working)
                        .addHeaderWriter(new org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter(
                                org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher.withDefaults().matcher("/api/**"),
                                new org.springframework.security.web.header.writers.StaticHeadersWriter("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"))))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/register", "/api/v1/auth/login", "/api/v1/auth/refresh",
                                "/api/v1/auth/logout", "/api/v1/auth/password/forgot", "/api/v1/auth/password/reset",
                                "/api/v1/auth/verify-email").permitAll()
                        .requestMatchers("/api/v1/payments/webhooks/**").permitAll()   // authenticated by provider signature
                        .requestMatchers(HttpMethod.GET, "/api/v1/products/**", "/api/v1/categories/**", "/api/v1/ecommerce/providers", "/api/v1/delivery-zones").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/groups", "/api/v1/groups/*", "/api/v1/groups/*/progress",
                                "/api/v1/groups/*/price-tiers").permitAll()
                        .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .requestMatchers("/actuator/health/**", "/actuator/info").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/dev/emails").permitAll()   // exists only when bulkmate.dev.enabled=true
                        .requestMatchers("/ws/**").permitAll()                         // STOMP frames are authenticated per message
                        .requestMatchers("/actuator/**", "/api/v1/admin/**").access(this::adminAccess)
                        .anyRequest().authenticated())
                .oauth2ResourceServer(o -> o.jwt(j -> j.decoder(decoder).jwtAuthenticationConverter(converter))
                        .authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
                .exceptionHandling(e -> e.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
                .addFilterAfter(new RateLimitFilter(limiter, props, mapper), BearerTokenAuthenticationFilter.class);
        return http.build();
    }

    /** ADMIN or SUPER_ADMIN, and (when require-admin-mfa is on) a session that passed a second factor. Enrolment endpoints are outside /admin, so an admin can still enrol. */
    private org.springframework.security.authorization.AuthorizationDecision adminAccess(java.util.function.Supplier<org.springframework.security.core.Authentication> auth,
                                                                                         org.springframework.security.web.access.intercept.RequestAuthorizationContext ctx) {
        var a = auth.get();
        if (a == null || !a.isAuthenticated()) return new org.springframework.security.authorization.AuthorizationDecision(false);
        var names = a.getAuthorities().stream().map(org.springframework.security.core.GrantedAuthority::getAuthority).collect(java.util.stream.Collectors.toSet());
        boolean admin = names.contains("ROLE_ADMIN") || names.contains("ROLE_SUPER_ADMIN");
        boolean mfa = !props.security().requireAdminMfa() || names.contains(UserJwtAuthenticationConverter.MFA_VERIFIED);
        return new org.springframework.security.authorization.AuthorizationDecision(admin && mfa);
    }

    private CorsConfigurationSource corsSource() {
        CorsConfiguration c = new CorsConfiguration();
        c.setAllowedOrigins(props.security().allowedOrigins());
        c.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        c.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key", "X-Request-Id"));
        c.setExposedHeaders(List.of("X-Request-Id", "Retry-After"));
        c.setAllowCredentials(false);
        c.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource s = new UrlBasedCorsConfigurationSource();
        s.registerCorsConfiguration("/**", c);
        return s;
    }

    private void write(jakarta.servlet.http.HttpServletResponse res, int status, String code, String msg, String path) throws java.io.IOException {
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        mapper.writeValue(res.getOutputStream(), new ApiError(Instant.now(), status, code, msg, path, MDC.get("requestId"), null, null));
    }
}
