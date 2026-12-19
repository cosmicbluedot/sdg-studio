package dev.sdg.server.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Emits standard RFC 8594 / draft-ietf-httpapi-deprecation-header headers on legacy
 * {@code /api/workspaces/**}, {@code /api/runs/**}, and {@code /api/v1/vend/**} routes
 * while preserving 100% backward compatibility.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class LegacyApiDeprecationFilter extends OncePerRequestFilter {

    public static final String SUNSET_DATE = "Wed, 31 Dec 2027 23:59:59 GMT";

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String uri = request.getRequestURI();
        String successor = resolveSuccessor(uri);
        if (successor != null) {
            response.setHeader("Deprecation", "true");
            response.setHeader("Sunset", SUNSET_DATE);
            response.setHeader("Link", "<" + successor + ">; rel=\"successor-version\"");
        }
        filterChain.doFilter(request, response);
    }

    static String resolveSuccessor(String uri) {
        if (uri == null) return null;
        if (uri.equals("/api/workspaces")) {
            return "/api/v1/projects";
        }
        if (uri.startsWith("/api/workspaces/")) {
            String rest = uri.substring("/api/workspaces/".length());
            if (rest.endsWith("/generate")) {
                return "/api/v1/projects/" + rest.substring(0, rest.length() - "/generate".length()) + "/runs";
            }
            if (rest.endsWith("/copy-mask/start")) {
                return "/api/v1/projects/" + rest.substring(0, rest.length() - "/copy-mask/start".length()) + "/copy-mask";
            }
            if (rest.endsWith("/rename")) {
                return "/api/v1/projects/" + rest.substring(0, rest.length() - "/rename".length());
            }
            return "/api/v1/projects/" + rest;
        }
        if (uri.equals("/api/runs") || uri.startsWith("/api/runs/")) {
            return "/api/v1" + uri.substring("/api".length());
        }
        if (uri.startsWith("/api/v1/vend/")) {
            String rest = uri.substring("/api/v1/vend/".length());
            int slash = rest.indexOf('/');
            if (slash < 0) {
                return "/api/v1/projects/" + rest + "/vend";
            }
            String project = rest.substring(0, slash);
            String tail = rest.substring(slash);
            return "/api/v1/projects/" + project + tail;
        }
        return null;
    }
}
