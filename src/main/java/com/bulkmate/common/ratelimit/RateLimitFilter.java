package com.bulkmate.common.ratelimit;

import com.bulkmate.common.api.ApiError;
import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.common.web.ClientIp;
import com.bulkmate.identity.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** Registered inside the security chain after bearer authentication so authenticated traffic is limited per user. */
@RequiredArgsConstructor
public class RateLimitFilter extends OncePerRequestFilter {
    private static final Duration WINDOW = Duration.ofMinutes(1);
    private final RateLimiter limiter;
    private final BulkMateProperties props;
    private final ObjectMapper mapper;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        return !props.rateLimit().enabled() || !req.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String path = req.getRequestURI();
        var cfg = props.rateLimit();
        String bucket;
        int limit;
        boolean byIp = false;
        if (path.startsWith("/api/v1/auth/")) {
            bucket = "auth";
            limit = cfg.authPerMinute();
            byIp = true;
        } else if (path.startsWith("/api/v1/payments/webhooks/")) {
            bucket = "webhook";
            limit = cfg.webhookPerMinute();
            byIp = true;
        } else if ("POST".equals(req.getMethod()) && (path.equals("/api/v1/products/submit") || path.equals("/api/v1/products/extract"))) {
            bucket = "submit";
            limit = cfg.submitPerMinute();
        } else {
            bucket = "api";
            limit = cfg.apiPerMinute();
        }
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        String who = !byIp && a != null && a.getPrincipal() instanceof AuthenticatedUser u ? "u:" + u.id() : "ip:" + ClientIp.of(req);
        if (!limiter.tryAcquire(bucket + ":" + who, limit, WINDOW)) {
            res.setStatus(429);
            res.setHeader("Retry-After", String.valueOf(WINDOW.toSeconds()));
            res.setContentType(MediaType.APPLICATION_JSON_VALUE);
            mapper.writeValue(res.getOutputStream(), new ApiError(Instant.now(), 429, "RATE_LIMITED",
                    "Too many requests, slow down", path, MDC.get("requestId"), null, null));
            return;
        }
        chain.doFilter(req, res);
    }
}
