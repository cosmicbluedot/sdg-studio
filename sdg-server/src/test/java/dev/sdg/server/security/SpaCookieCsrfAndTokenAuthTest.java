package dev.sdg.server.security;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class SpaCookieCsrfAndTokenAuthTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.auth.mode", () -> "none");
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired
    MockMvc mvc;

    @Test
    void enforcesSpaCookieCsrfInNoneModeWhileBypassingCookieLessAndStatelessRequests() throws Exception {
        // 1. Cookie-less local POST (CLI / curl / SDK) bypasses CSRF
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"csrf-cookieless\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":5}"))
                .andExpect(status().isCreated());

        // Seed XSRF-TOKEN cookie from GET
        MvcResult getRes = mvc.perform(get("/api/metadata"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie xsrfCookie = getRes.getResponse().getCookie("XSRF-TOKEN");
        String xsrfValue = (xsrfCookie != null && xsrfCookie.getValue() != null && !xsrfCookie.getValue().isBlank())
                ? xsrfCookie.getValue()
                : "manual-xsrf-token-value";

        // 2. Browser request carrying Servlet Cookie WITHOUT X-XSRF-TOKEN header is rejected with 403
        mvc.perform(post("/api/v1/projects")
                        .cookie(new Cookie("XSRF-TOKEN", xsrfValue))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"csrf-cookie-blocked\",\"dialect\":\"POSTGRESQL\"}"))
                .andExpect(status().isForbidden());

        // 3. Browser request carrying raw Cookie header WITHOUT X-XSRF-TOKEN header is rejected with 403
        mvc.perform(post("/api/v1/projects")
                        .header(HttpHeaders.COOKIE, "XSRF-TOKEN=" + xsrfValue)
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, "   ")
                        .header(HttpHeaders.AUTHORIZATION, "Basic dXNlcjpwYXNz")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"csrf-header-blocked\",\"dialect\":\"POSTGRESQL\"}"))
                .andExpect(status().isForbidden());

        // 4. Browser request carrying XSRF-TOKEN cookie WITH matching X-XSRF-TOKEN header succeeds
        mvc.perform(post("/api/v1/projects")
                        .cookie(new Cookie("XSRF-TOKEN", xsrfValue))
                        .header("X-XSRF-TOKEN", xsrfValue)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"csrf-cookie-valid\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":5}"))
                .andExpect(status().isCreated());

        // 5. Stateless X-SDG-API-Key bypasses CSRF even when cookies are present
        mvc.perform(delete("/api/v1/projects/csrf-cookie-valid")
                        .cookie(new Cookie("XSRF-TOKEN", xsrfValue))
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, "sdg_pat_stateless_key"))
                .andExpect(status().isNoContent());

        // 6. Stateless Authorization: Bearer bypasses CSRF even when cookies are present
        mvc.perform(delete("/api/v1/projects/csrf-cookieless")
                        .cookie(new Cookie("XSRF-TOKEN", xsrfValue))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer eyJhbGciOiJSUzI1NiJ9.payload.sig"))
                .andExpect(status().isNoContent());
    }

    @Test
    void apiTokenFilterPreservesExistingAuthAndRejectsInvalidOrNonPatTokens() throws Exception {
        InMemorySecurityRepository repo = new InMemorySecurityRepository();
        SecurityRepository.CreatedApiToken validPat = repo.createApiToken(
                "ci-bot", "owner-1", "demo", ProjectRole.EDITOR, Instant.now().plus(1, ChronoUnit.DAYS));
        ApiTokenAuthenticationFilter filter = new ApiTokenAuthenticationFilter(repo);

        try {
            // Existing authentication is never overwritten
            SdgPrincipal existing = SdgPrincipal.openLocalAdmin();
            SecurityContextHolder.getContext().setAuthentication(new SdgPrincipalAuthenticationToken(existing));
            MockHttpServletRequest preAuthed = new MockHttpServletRequest("GET", "/api/v1/projects");
            preAuthed.addHeader(ApiTokenAuthenticationFilter.API_KEY_HEADER, validPat.plaintextSecret());
            filter.doFilter(preAuthed, new MockHttpServletResponse(), new MockFilterChain());
            assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal()).isSameAs(existing);

            // Blank X-SDG-API-Key falls through and leaves context unauthenticated
            SecurityContextHolder.clearContext();
            MockHttpServletRequest blankKey = new MockHttpServletRequest("GET", "/api/v1/projects");
            blankKey.addHeader(ApiTokenAuthenticationFilter.API_KEY_HEADER, "   ");
            filter.doFilter(blankKey, new MockHttpServletResponse(), new MockFilterChain());
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

            // Non-PAT raw value in X-SDG-API-Key is rejected cleanly
            SecurityContextHolder.clearContext();
            MockHttpServletRequest nonPatKey = new MockHttpServletRequest("GET", "/api/v1/projects");
            nonPatKey.addHeader(ApiTokenAuthenticationFilter.API_KEY_HEADER, "not-a-pat-secret");
            filter.doFilter(nonPatKey, new MockHttpServletResponse(), new MockFilterChain());
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

            // Non-Bearer Authorization header is ignored cleanly
            SecurityContextHolder.clearContext();
            MockHttpServletRequest basicAuth = new MockHttpServletRequest("GET", "/api/v1/projects");
            basicAuth.addHeader(HttpHeaders.AUTHORIZATION, "Basic dXNlcjpwYXNz");
            filter.doFilter(basicAuth, new MockHttpServletResponse(), new MockFilterChain());
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

            // Unknown PAT in Bearer header is rejected cleanly
            SecurityContextHolder.clearContext();
            MockHttpServletRequest unknownPat = new MockHttpServletRequest("GET", "/api/v1/projects");
            unknownPat.addHeader(HttpHeaders.AUTHORIZATION, "Bearer sdg_pat_unknown_token_value");
            filter.doFilter(unknownPat, new MockHttpServletResponse(), new MockFilterChain());
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

            // Valid PAT in X-SDG-API-Key authenticates cleanly
            SecurityContextHolder.clearContext();
            MockHttpServletRequest validKeyReq = new MockHttpServletRequest("GET", "/api/v1/projects");
            validKeyReq.addHeader(ApiTokenAuthenticationFilter.API_KEY_HEADER, "  " + validPat.plaintextSecret() + "  ");
            filter.doFilter(validKeyReq, new MockHttpServletResponse(), new MockFilterChain());
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isInstanceOf(SdgPrincipalAuthenticationToken.class);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
