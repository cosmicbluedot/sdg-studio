package dev.sdg.server.api;

import dev.sdg.server.SdgProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitFilterTest {

    @Test
    void enforcesPerCallerTokenBucketAndReturns429ProblemDetail() throws Exception {
        SdgProperties props = new SdgProperties(
                null, null, null, null, null, null,
                true, true, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null),
                new SdgProperties.RateLimitProperties(true, 2, 4)
        );
        RateLimitFilter filter = new RateLimitFilter(props);

        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/projects");
            req.addHeader("X-SDG-API-Key", "sdg_pat_caller_a");
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
            assertThat(res.getHeader("X-RateLimit-Limit")).isEqualTo("2");
        }

        // 3rd request from caller A is rejected with 429
        MockHttpServletRequest blockedReq = new MockHttpServletRequest("GET", "/api/v1/projects");
        blockedReq.addHeader("X-SDG-API-Key", "sdg_pat_caller_a");
        MockHttpServletResponse blockedRes = new MockHttpServletResponse();
        filter.doFilter(blockedReq, blockedRes, new MockFilterChain());
        assertThat(blockedRes.getStatus()).isEqualTo(429);
        assertThat(blockedRes.getContentType()).contains("application/problem+json");
        assertThat(blockedRes.getHeader("Retry-After")).isNotBlank();
        assertThat(blockedRes.getContentAsString()).contains("rate_limit_exceeded");

        // Distinct caller B still has full bucket
        MockHttpServletRequest callerB = new MockHttpServletRequest("GET", "/api/v1/projects");
        callerB.addHeader("X-SDG-API-Key", "sdg_pat_caller_b");
        MockHttpServletResponse resB = new MockHttpServletResponse();
        filter.doFilter(callerB, resB, new MockFilterChain());
        assertThat(resB.getStatus()).isEqualTo(200);
    }

    @Test
    void bypassesActuatorAndOpenApiDocsEndpoints() throws Exception {
        SdgProperties props = new SdgProperties(
                null, null, null, null, null, null,
                true, true, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null),
                new SdgProperties.RateLimitProperties(true, 1, 1)
        );
        RateLimitFilter filter = new RateLimitFilter(props);
        for (String path : List.of("/actuator/health/readiness", "/api/v1/openapi.json", "/api/v1/docs", "/projects/demo")) {
            for (int i = 0; i < 3; i++) {
                MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
                MockHttpServletResponse res = new MockHttpServletResponse();
                filter.doFilter(req, res, new MockFilterChain());
                assertThat(res.getStatus()).isEqualTo(200);
                assertThat(res.getHeader("X-RateLimit-Limit")).isNull();
            }
        }
    }

    @Test
    void routesRangeAndHeadRequestsOnRunFilesIntoIsolatedRangeBucket() throws Exception {
        SdgProperties defaultProps = new SdgProperties(
                null, null, null, null, null, null,
                true, true, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null),
                new SdgProperties.RateLimitProperties(true, 1, 2)
        );
        assertThat(defaultProps.rateLimit().rangeRequestsPerMinute()).isEqualTo(1800);

        SdgProperties props = new SdgProperties(
                null, null, null, null, null, null,
                true, true, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null),
                new SdgProperties.RateLimitProperties(true, 1, 2, 4)
        );
        RateLimitFilter filter = new RateLimitFilter(props);

        // Exhaust general "api:" bucket (1 rpm) on a plain GET without Range header
        MockHttpServletRequest apiReq = new MockHttpServletRequest("GET", "/api/v1/runs/run-1/files/data.parquet");
        apiReq.addHeader("X-SDG-API-Key", "sdg_pat_duckdb");
        MockHttpServletResponse apiRes = new MockHttpServletResponse();
        filter.doFilter(apiReq, apiRes, new MockFilterChain());
        assertThat(apiRes.getStatus()).isEqualTo(200);
        assertThat(apiRes.getHeader("X-RateLimit-Limit")).isEqualTo("1");

        // Second plain GET without Range fails with 429 on "api:" bucket
        MockHttpServletRequest apiBlocked = new MockHttpServletRequest("GET", "/api/v1/runs/run-1/files/data.parquet");
        apiBlocked.addHeader("X-SDG-API-Key", "sdg_pat_duckdb");
        MockHttpServletResponse apiBlockedRes = new MockHttpServletResponse();
        filter.doFilter(apiBlocked, apiBlockedRes, new MockFilterChain());
        assertThat(apiBlockedRes.getStatus()).isEqualTo(429);

        // Dedicated "range:" bucket (limit=4) still serves HEAD and GET+Range on /api/v1/runs/*/files/**
        MockHttpServletRequest headReq = new MockHttpServletRequest("HEAD", "/api/v1/runs/run-1/files/data.parquet");
        headReq.addHeader("X-SDG-API-Key", "sdg_pat_duckdb");
        MockHttpServletResponse headRes = new MockHttpServletResponse();
        filter.doFilter(headReq, headRes, new MockFilterChain());
        assertThat(headRes.getStatus()).isEqualTo(200);
        assertThat(headRes.getHeader("X-RateLimit-Limit")).isEqualTo("4");

        for (int i = 0; i < 3; i++) {
            MockHttpServletRequest rangeReq = new MockHttpServletRequest("GET", "/api/v1/runs/run-1/files/sub/data.parquet");
            rangeReq.addHeader("X-SDG-API-Key", "sdg_pat_duckdb");
            rangeReq.addHeader("Range", "bytes=0-15");
            MockHttpServletResponse rangeRes = new MockHttpServletResponse();
            filter.doFilter(rangeReq, rangeRes, new MockFilterChain());
            assertThat(rangeRes.getStatus()).isEqualTo(200);
            assertThat(rangeRes.getHeader("X-RateLimit-Limit")).isEqualTo("4");
        }

        // 5th range request exceeds range bucket limit=4
        MockHttpServletRequest overRange = new MockHttpServletRequest("GET", "/api/v1/runs/run-1/files/data.parquet");
        overRange.addHeader("X-SDG-API-Key", "sdg_pat_duckdb");
        overRange.addHeader("Range", "bytes=16-31");
        MockHttpServletResponse overRangeRes = new MockHttpServletResponse();
        filter.doFilter(overRange, overRangeRes, new MockFilterChain());
        assertThat(overRangeRes.getStatus()).isEqualTo(429);
    }
}
