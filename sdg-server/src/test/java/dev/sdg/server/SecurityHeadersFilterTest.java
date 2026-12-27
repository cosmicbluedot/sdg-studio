package dev.sdg.server;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityHeadersFilterTest {

    private final SecurityHeadersFilter filter = new SecurityHeadersFilter();

    @Test
    void appliesSpaWasmCspOnlyToGetOrHeadSpaAndAssetRoutes() throws Exception {
        for (String method : List.of("GET", "HEAD")) {
            for (String path : List.of("/", "/index.html", "/projects", "/projects/demo", "/admin", "/admin/users", "/assets/app.js")) {
                MockHttpServletRequest req = new MockHttpServletRequest(method, path);
                MockHttpServletResponse res = new MockHttpServletResponse();
                filter.doFilter(req, res, new MockFilterChain());

                String csp = res.getHeader("Content-Security-Policy");
                assertThat(csp).isEqualTo(SecurityHeadersFilter.CSP_SPA)
                        .contains("'wasm-unsafe-eval'")
                        .contains("worker-src 'self'");
                assertThat(res.getHeader("Cross-Origin-Opener-Policy")).isNull();
                assertThat(res.getHeader("Cross-Origin-Embedder-Policy")).isNull();
            }
        }

        // POST /projects or sibling non-SPA prefixes like /projects-foo and /admin-foo never receive wasm-unsafe-eval
        MockHttpServletRequest postProjects = new MockHttpServletRequest("POST", "/projects");
        MockHttpServletResponse postRes = new MockHttpServletResponse();
        filter.doFilter(postProjects, postRes, new MockFilterChain());
        assertThat(postRes.getHeader("Content-Security-Policy"))
                .isEqualTo(SecurityHeadersFilter.CSP_DEFAULT)
                .doesNotContain("wasm-unsafe-eval");

        for (String nonSpa : List.of("/projects-foo", "/admin-foo", "/oauth2/authorization/sdg", "/login", "/.well-known/jwks.json", "/error", "/favicon.ico", "/logo.svg", "/icon.png")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", nonSpa);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getHeader("Content-Security-Policy"))
                    .isEqualTo(SecurityHeadersFilter.CSP_DEFAULT)
                    .doesNotContain("wasm-unsafe-eval");
        }
    }

    @Test
    void routesApiHtmlJsonAndActuatorCspSeparately() throws Exception {
        for (String[] pair : List.of(
                new String[]{"/api/v1/docs", null},
                new String[]{"/api/v1/runs/run-123/attestation", "format=html"},
                new String[]{"/api/v1/projects/demo/profile/attestation", "foo=1&format=HTML"}
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", pair[0]);
            if (pair[1] != null) req.setQueryString(pair[1]);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getHeader("Content-Security-Policy")).isEqualTo(SecurityHeadersFilter.CSP_API_HTML);
        }

        for (String strictPath : List.of(
                "/api/v1/projects",
                "/api/v1/runs/run-123/attestation",
                "/api/v1/runs/a/b/attestation",
                "/actuator/health"
        )) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", strictPath);
            if (strictPath.endsWith("/attestation") && strictPath.contains("/a/b/")) {
                req.setQueryString("format=html");
            }
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getHeader("Content-Security-Policy")).isEqualTo(SecurityHeadersFilter.CSP_API_STRICT);
            assertThat(res.getHeader("Cross-Origin-Opener-Policy")).isNull();
            assertThat(res.getHeader("Cross-Origin-Embedder-Policy")).isNull();
        }
    }

    @Test
    void setsImmutableCacheControlOnlyOnNonErrorGetOrHeadAssets() throws Exception {
        MockHttpServletRequest okReq = new MockHttpServletRequest("GET", "/assets/duckdb-eh.wasm");
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        filter.doFilter(okReq, okRes, (_, r) -> ((HttpServletResponse) r).setStatus(200));
        assertThat(okRes.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("public, max-age=31536000, immutable");

        MockHttpServletRequest headReq = new MockHttpServletRequest("HEAD", "/assets/app.js");
        MockHttpServletResponse headRes = new MockHttpServletResponse();
        filter.doFilter(headReq, headRes, (_, r) -> ((HttpServletResponse) r).setStatus(200));
        assertThat(headRes.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("public, max-age=31536000, immutable");

        MockHttpServletRequest errReq = new MockHttpServletRequest("GET", "/assets/missing.js");
        MockHttpServletResponse errRes = new MockHttpServletResponse();
        filter.doFilter(errReq, errRes, (_, r) -> ((HttpServletResponse) r).sendError(404));
        assertThat(errRes.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");

        MockHttpServletRequest boomReq = new MockHttpServletRequest("GET", "/assets/boom.js");
        MockHttpServletResponse boomRes = new MockHttpServletResponse();
        assertThatThrownBy(() -> filter.doFilter(boomReq, boomRes, (_, _) -> {
            throw new ServletException("uncaught downstream error");
        })).isInstanceOf(ServletException.class);
        assertThat(boomRes.getHeader(HttpHeaders.CACHE_CONTROL)).doesNotContain("immutable");
    }
}
