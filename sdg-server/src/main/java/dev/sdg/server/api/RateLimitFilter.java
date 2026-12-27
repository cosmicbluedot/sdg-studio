package dev.sdg.server.api;

import dev.sdg.server.GlobalExceptionHandler;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.security.ApiTokenAuthenticationFilter;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.storage.ContentHashing;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight, bounded-memory per-caller (token / authenticated user / IP) token-bucket rate limiter
 * for {@code /api/**} traffic, with a higher separate lane for high-throughput Data Vending endpoints.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 50)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final int MAX_BUCKETS = 10_000;
    private static final long STALE_NANOS = 120_000_000_000L;

    private final SdgProperties props;
    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final JsonMapper mapper = JsonMapper.builder().build();

    public RateLimitFilter(SdgProperties props) {
        this.props = props;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!props.rateLimit().isEnabled()) return true;
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) return true;
        String uri = request.getRequestURI();
        return uri == null || !uri.startsWith("/api/")
                || uri.equals("/api/v1/openapi.json")
                || uri.equals("/api/v1/docs");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String uri = request.getRequestURI();
        boolean rangeLane = isRangeBucketRequest(request, uri);
        boolean vendingLane = !rangeLane && isVendingUri(uri);
        int limit = rangeLane
                ? props.rateLimit().rangeRequestsPerMinute()
                : (vendingLane
                        ? props.rateLimit().vendRequestsPerMinute()
                        : props.rateLimit().requestsPerMinute());
        String prefix = rangeLane ? "range:" : (vendingLane ? "vend:" : "api:");
        String key = prefix + resolveCallerKey(request);

        long now = System.nanoTime();
        if (buckets.size() > MAX_BUCKETS) {
            buckets.entrySet().removeIf(e -> now - e.getValue().lastAccessNanos > STALE_NANOS);
        }
        TokenBucket bucket = buckets.computeIfAbsent(key, _ -> new TokenBucket(limit, now));
        ConsumeResult result = bucket.tryConsume(limit, now);

        response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(Math.max(0, result.remaining)));

        if (!result.allowed) {
            long retrySec = Math.max(1L, result.retryAfterSeconds);
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retrySec));
            ProblemDetail pd = GlobalExceptionHandler.problem(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "rate_limit_exceeded",
                    "Too Many Requests",
                    "Rate limit of " + limit + " requests/minute exceeded. Retry in " + retrySec + "s.",
                    request
            );
            response.getWriter().write(mapper.writeValueAsString(pd));
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static boolean isRangeBucketRequest(HttpServletRequest request, String uri) {
        if (!isRunFilesUri(uri)) return false;
        String method = request.getMethod();
        if ("HEAD".equalsIgnoreCase(method)) return true;
        if ("GET".equalsIgnoreCase(method)) {
            String rangeHdr = request.getHeader(HttpHeaders.RANGE);
            return rangeHdr != null && !rangeHdr.isBlank();
        }
        return false;
    }

    private static boolean isRunFilesUri(String uri) {
        if (uri == null || !uri.startsWith("/api/v1/runs/")) return false;
        int filesIdx = uri.indexOf("/files/", "/api/v1/runs/".length());
        if (filesIdx <= "/api/v1/runs/".length()) return false;
        String runIdSegment = uri.substring("/api/v1/runs/".length(), filesIdx);
        return !runIdSegment.isEmpty() && runIdSegment.indexOf('/') < 0;
    }

    private static boolean isVendingUri(String uri) {
        return uri.endsWith("/vend")
                || uri.contains("/scenarios/")
                || uri.contains("/leases");
    }

    private static String resolveCallerKey(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof SdgPrincipal p && p.userId() != null) {
            return "u:" + p.userId();
        }
        String apiKey = request.getHeader(ApiTokenAuthenticationFilter.API_KEY_HEADER);
        if (apiKey != null && !apiKey.isBlank()) {
            return "k:" + ContentHashing.sha256Hex(apiKey).substring(0, 16);
        }
        String authHdr = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authHdr != null && authHdr.startsWith("Bearer ") && authHdr.length() > 16) {
            return "b:" + ContentHashing.sha256Hex(authHdr.substring(7)).substring(0, 16);
        }
        String remote = request.getRemoteAddr();
        return "ip:" + (remote != null ? remote : "unknown");
    }

    private record ConsumeResult(boolean allowed, int remaining, long retryAfterSeconds) {}

    private static final class TokenBucket {
        private double tokens;
        private long lastRefillNanos;
        private volatile long lastAccessNanos;

        TokenBucket(int capacity, long nowNanos) {
            this.tokens = capacity;
            this.lastRefillNanos = nowNanos;
            this.lastAccessNanos = nowNanos;
        }

        synchronized ConsumeResult tryConsume(int capacity, long nowNanos) {
            double ratePerNano = capacity / 60_000_000_000.0;
            long elapsed = Math.max(0L, nowNanos - lastRefillNanos);
            tokens = Math.min(capacity, tokens + elapsed * ratePerNano);
            lastRefillNanos = nowNanos;
            lastAccessNanos = nowNanos;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return new ConsumeResult(true, (int) Math.floor(tokens), 0);
            }
            double needed = 1.0 - tokens;
            long retrySec = (long) Math.ceil(needed / (capacity / 60.0));
            return new ConsumeResult(false, 0, Math.max(1L, retrySec));
        }
    }
}
