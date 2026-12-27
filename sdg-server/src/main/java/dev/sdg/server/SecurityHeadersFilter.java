package dev.sdg.server;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Locale;

/**
 * Applies OWASP-recommended HTTP security headers with 4-way pre-filter CSP routing:
 * SPA routes receive {@code 'wasm-unsafe-eval'} and {@code worker-src 'self'}, HTML API docs/attestations
 * receive strict sandboxed HTML CSP, JSON/API/actuator routes receive {@code default-src 'none'},
 * and auth/static non-SPA routes receive standard non-WASM CSP. Never emits {@code COOP} or {@code COEP}.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class SecurityHeadersFilter extends OncePerRequestFilter {

    static final String CSP_SPA = String.join("; ",
            "default-src 'self'",
            "script-src 'self' 'wasm-unsafe-eval'",
            "worker-src 'self'",
            "style-src 'self' 'unsafe-inline'",
            "img-src 'self' data: blob:",
            "font-src 'self' data:",
            "connect-src 'self'",
            "object-src 'none'",
            "base-uri 'self'",
            "frame-ancestors 'none'",
            "form-action 'self'"
    );

    static final String CSP_API_HTML = String.join("; ",
            "default-src 'none'",
            "style-src 'unsafe-inline'",
            "img-src 'self' data:",
            "object-src 'none'",
            "base-uri 'none'",
            "frame-ancestors 'none'",
            "form-action 'none'"
    );

    static final String CSP_API_STRICT = String.join("; ",
            "default-src 'none'",
            "frame-ancestors 'none'",
            "base-uri 'none'",
            "form-action 'none'"
    );

    static final String CSP_DEFAULT = String.join("; ",
            "default-src 'self'",
            "script-src 'self'",
            "style-src 'self' 'unsafe-inline'",
            "img-src 'self' data: blob:",
            "font-src 'self' data:",
            "connect-src 'self'",
            "object-src 'none'",
            "base-uri 'self'",
            "frame-ancestors 'none'",
            "form-action 'self'"
    );

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String method = request.getMethod();
        boolean isGetOrHead = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        String path = normalizePath(request);

        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=()");
        response.setHeader("Content-Security-Policy", resolveCsp(isGetOrHead, path, request.getQueryString()));

        if (request.isSecure()) {
            response.setHeader("Strict-Transport-Security", "max-age=31536000; includeSubDomains");
        }

        if (path.startsWith("/api/") || path.equals("/api")) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate");
            response.setHeader(HttpHeaders.PRAGMA, "no-cache");
        }

        if (isGetOrHead && path.startsWith("/assets/")) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "public, max-age=31536000, immutable");
            HttpServletResponse wrapped = new AssetCacheControlWrapper(response);
            boolean completedNormally = false;
            try {
                filterChain.doFilter(request, wrapped);
                completedNormally = true;
            } finally {
                if ((!completedNormally || wrapped.getStatus() >= 400) && !response.isCommitted()) {
                    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
                }
            }
            return;
        }

        filterChain.doFilter(request, response);
    }

    static String resolveCsp(boolean isGetOrHead, String path, String queryString) {
        if (isGetOrHead && isSpaOrAssetPath(path)) {
            return CSP_SPA;
        }
        if (isApiHtmlPath(path, queryString)) {
            return CSP_API_HTML;
        }
        if (path.startsWith("/api/") || path.equals("/api")
                || path.startsWith("/actuator/") || path.equals("/actuator")) {
            return CSP_API_STRICT;
        }
        return CSP_DEFAULT;
    }

    private static boolean isSpaOrAssetPath(String path) {
        return path.equals("/")
                || path.equals("/index.html")
                || path.equals("/projects")
                || path.startsWith("/projects/")
                || path.equals("/admin")
                || path.startsWith("/admin/")
                || path.startsWith("/assets/");
    }

    private static boolean isApiHtmlPath(String path, String queryString) {
        if (path.equals("/api/v1/docs")) {
            return true;
        }
        if (!hasHtmlFormatQuery(queryString)) {
            return false;
        }
        if (path.startsWith("/api/v1/runs/") && path.endsWith("/attestation")) {
            String inner = path.substring("/api/v1/runs/".length(), path.length() - "/attestation".length());
            return !inner.isEmpty() && !inner.contains("/");
        }
        if (path.startsWith("/api/v1/projects/") && path.endsWith("/profile/attestation")) {
            String inner = path.substring("/api/v1/projects/".length(), path.length() - "/profile/attestation".length());
            return !inner.isEmpty() && !inner.contains("/");
        }
        return false;
    }

    private static boolean hasHtmlFormatQuery(String queryString) {
        if (queryString == null || queryString.isBlank()) {
            return false;
        }
        for (String param : queryString.split("&")) {
            int eq = param.indexOf('=');
            if (eq > 0) {
                String key = param.substring(0, eq).trim();
                String val = param.substring(eq + 1).trim();
                if ("format".equalsIgnoreCase(key) && "html".equalsIgnoreCase(val.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String normalizePath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) return "";
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            uri = uri.substring(ctx.length());
        }
        return uri;
    }

    private static final class AssetCacheControlWrapper extends HttpServletResponseWrapper {
        AssetCacheControlWrapper(HttpServletResponse response) {
            super(response);
        }

        @Override
        public void setStatus(int sc) {
            if (sc >= 400) {
                setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            }
            super.setStatus(sc);
        }

        @Override
        public void sendError(int sc) throws IOException {
            setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            super.sendError(sc);
        }

        @Override
        public void sendError(int sc, String msg) throws IOException {
            setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            super.sendError(sc, msg);
        }
    }
}
