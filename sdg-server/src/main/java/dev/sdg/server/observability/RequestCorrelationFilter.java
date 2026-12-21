package dev.sdg.server.observability;

import dev.sdg.server.RequestIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTTP MDC correlation filter extending {@link RequestIdFilter}.
 *
 * <p>Attaches sanitized {@code requestId}, {@code project}, and {@code runId} keys to SLF4J MDC
 * for every inbound HTTP request, emits {@code X-Request-Id} on every response, and guarantees
 * MDC cleanup in {@code finally} blocks (even when downstream filters or controllers throw).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestCorrelationFilter extends RequestIdFilter {

    public static final String MDC_PROJECT_KEY = "project";
    public static final String MDC_RUN_ID_KEY = "runId";
    public static final String HEADER_PROJECT = "X-SDG-Project";
    public static final String HEADER_RUN_ID = "X-SDG-Run-Id";

    private static final Pattern SAFE_CORRELATION_VALUE = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final Pattern PROJECT_PATH_PATTERN = Pattern.compile("^/api(?:/v1)?/(?:projects|workspaces)/([^/]+)(?:/.*)?$");
    private static final Pattern RUN_PATH_PATTERN = Pattern.compile("^/api(?:/v1)?/runs/([^/]+)(?:/.*)?$");

    @Override
    protected void doCorrelatedFilter(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String uri = request.getRequestURI();
        String project = resolveCorrelationValue(extractPathGroup(PROJECT_PATH_PATTERN, uri), request.getHeader(HEADER_PROJECT));
        String runId = resolveCorrelationValue(extractPathGroup(RUN_PATH_PATTERN, uri), request.getHeader(HEADER_RUN_ID));

        if (project != null) {
            MDC.put(MDC_PROJECT_KEY, project);
        }
        if (runId != null) {
            MDC.put(MDC_RUN_ID_KEY, runId);
        }
        try {
            filterChain.doFilter(request, response);
        } finally {
            if (project != null) {
                MDC.remove(MDC_PROJECT_KEY);
            }
            if (runId != null) {
                MDC.remove(MDC_RUN_ID_KEY);
            }
        }
    }

    static String resolveCorrelationValue(String pathCandidate, String headerCandidate) {
        String fromPath = sanitizeToken(pathCandidate);
        if (fromPath != null && !"import-zip".equals(fromPath)) {
            return fromPath;
        }
        return sanitizeToken(headerCandidate);
    }

    static String extractPathGroup(Pattern pattern, String uri) {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        Matcher matcher = pattern.matcher(uri);
        if (!matcher.matches()) {
            return null;
        }
        try {
            return URLDecoder.decode(matcher.group(1), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String sanitizeToken(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return SAFE_CORRELATION_VALUE.matcher(trimmed).matches() ? trimmed : null;
    }
}
