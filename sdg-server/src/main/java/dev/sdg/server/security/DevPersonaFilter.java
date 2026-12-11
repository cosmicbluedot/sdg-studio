package dev.sdg.server.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Local developer role-switcher filter — ONLY registered when {@code SDG_AUTH_MODE=dev}.
 * Reads {@code X-SDG-Dev-User} header or {@code sdg_dev_persona} cookie to impersonate one of the
 * 5 built-in dev personas matching the Keycloak {@code sdg-dev} realm.
 */
public class DevPersonaFilter extends OncePerRequestFilter {

    public static final String HEADER_NAME = "X-SDG-Dev-User";
    public static final String COOKIE_NAME = "sdg_dev_persona";

    private final SecurityRepository securityRepo;

    public DevPersonaFilter(SecurityRepository securityRepo) {
        this.securityRepo = securityRepo;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            String key = request.getHeader(HEADER_NAME);
            if ((key == null || key.isBlank()) && request.getCookies() != null) {
                for (Cookie c : request.getCookies()) {
                    if (COOKIE_NAME.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                        key = c.getValue();
                        break;
                    }
                }
            }
            DevPersonas.DevPersona persona = DevPersonas.find(key).orElseGet(DevPersonas::defaultPersona);
            SecurityRepository.UserRecord provisioned = securityRepo.upsertUserOnLogin(
                    "dev-switcher", persona.id(), persona.email(), persona.displayName(), persona.appAdmin()
            );
            SdgPrincipal principal = new SdgPrincipal(
                    provisioned.userId(),
                    provisioned.issuer(),
                    provisioned.subject(),
                    provisioned.email(),
                    provisioned.displayName(),
                    provisioned.appAdmin(),
                    persona.groups(),
                    SdgPrincipal.AuthMethod.DEV_SWITCHER,
                    null,
                    null
            );
            SecurityContextHolder.getContext()
                    .setAuthentication(new SdgPrincipalAuthenticationToken(principal));
        }
        filterChain.doFilter(request, response);
    }
}
