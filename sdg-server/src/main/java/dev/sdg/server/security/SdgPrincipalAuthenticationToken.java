package dev.sdg.server.security;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Unified Spring Security {@link org.springframework.security.core.Authentication} carrying an
 * immutable {@link SdgPrincipal}.
 */
public class SdgPrincipalAuthenticationToken extends AbstractAuthenticationToken {

    private final SdgPrincipal principal;

    public SdgPrincipalAuthenticationToken(SdgPrincipal principal) {
        super(buildAuthorities(principal));
        this.principal = principal;
        setAuthenticated(true);
    }

    private static Collection<? extends GrantedAuthority> buildAuthorities(SdgPrincipal p) {
        List<GrantedAuthority> auths = new ArrayList<>();
        auths.add(new SimpleGrantedAuthority("ROLE_USER"));
        if (p.appAdmin()) {
            auths.add(new SimpleGrantedAuthority("ROLE_APP_ADMIN"));
        }
        return auths;
    }

    @Override
    public Object getCredentials() {
        return "";
    }

    @Override
    public SdgPrincipal getPrincipal() {
        return principal;
    }

    @Override
    public String getName() {
        return principal.actorLabel();
    }
}
