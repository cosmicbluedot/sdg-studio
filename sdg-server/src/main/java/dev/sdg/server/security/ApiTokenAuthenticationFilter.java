package dev.sdg.server.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Optional;
import java.util.Set;

/**
 * Authenticates CI/CD &amp; automation requests carrying a Scoped API Token ({@code sdg_pat_...})
 * via either {@code X-SDG-API-Key} or {@code Authorization: Bearer sdg_pat_...}.
 */
public class ApiTokenAuthenticationFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-SDG-API-Key";

    private final SecurityRepository securityRepo;

    public ApiTokenAuthenticationFilter(SecurityRepository securityRepo) {
        this.securityRepo = securityRepo;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            String rawToken = extractToken(request);
            if (rawToken != null && rawToken.startsWith(ApiTokenGenerator.PREFIX)) {
                Optional<SecurityRepository.ApiTokenRecord> matched = securityRepo.authenticateApiToken(rawToken);
                if (matched.isPresent()) {
                    SecurityRepository.ApiTokenRecord tok = matched.get();
                    SdgPrincipal principal = new SdgPrincipal(
                            "token:" + tok.tokenId(),
                            "sdg-api-token",
                            tok.tokenId(),
                            "token:" + tok.tokenName() + "@sdg.local",
                            "API Token (" + tok.tokenName() + ")",
                            false,
                            Set.of(),
                            SdgPrincipal.AuthMethod.API_TOKEN,
                            tok.projectScope(),
                            tok.role()
                    );
                    SecurityContextHolder.getContext()
                            .setAuthentication(new SdgPrincipalAuthenticationToken(principal));
                }
            }
        }
        filterChain.doFilter(request, response);
    }

    public static String extractToken(HttpServletRequest request) {
        String apiKey = request.getHeader(API_KEY_HEADER);
        if (apiKey != null && !apiKey.isBlank()) {
            return apiKey.trim();
        }
        String auth = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (auth != null && auth.startsWith("Bearer ")) {
            String candidate = auth.substring(7).trim();
            if (candidate.startsWith(ApiTokenGenerator.PREFIX)) {
                return candidate;
            }
        }
        return null;
    }
}
