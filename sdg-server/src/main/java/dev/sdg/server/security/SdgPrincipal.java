package dev.sdg.server.security;

import java.io.Serializable;
import java.util.Locale;
import java.util.Set;

/**
 * Unified immutable security principal representing an authenticated caller across all auth flows:
 * Server-Side BFF OIDC session, Bearer JWT (Reusable BFF Gateway), Scoped API Token, Dev Role Switcher,
 * or Open local quickstart mode.
 */
public record SdgPrincipal(
        String userId,
        String issuer,
        String subject,
        String email,
        String displayName,
        boolean appAdmin,
        Set<String> groups,
        AuthMethod authMethod,
        String tokenProjectScope,
        ProjectRole tokenRole
) implements Serializable {
    public enum AuthMethod {
        OPEN,
        DEV_SWITCHER,
        OIDC_SESSION,
        BEARER_JWT,
        API_TOKEN
    }

    public SdgPrincipal {
        groups = groups == null ? Set.of() : Set.copyOf(groups);
        authMethod = authMethod == null ? AuthMethod.OPEN : authMethod;
    }

    public static SdgPrincipal openLocalAdmin() {
        return new SdgPrincipal(
                "local-admin",
                "local",
                "local-admin",
                "local@sdg.studio",
                "Local Admin",
                true,
                Set.of("sdg-admins"),
                AuthMethod.OPEN,
                null,
                null
        );
    }

    public String actorLabel() {
        if (email != null && !email.isBlank()) return email;
        if (displayName != null && !displayName.isBlank()) return displayName;
        return userId != null ? userId : subject;
    }

    /** Normalized group names (strips leading '/' from Keycloak group paths so both match cleanly). */
    public Set<String> normalizedGroups() {
        if (groups.isEmpty()) return Set.of();
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String g : groups) {
            if (g == null || g.isBlank()) continue;
            String trimmed = g.trim();
            out.add(trimmed);
            out.add(trimmed.toLowerCase(Locale.ROOT));
            if (trimmed.startsWith("/")) {
                String bare = trimmed.substring(1);
                out.add(bare);
                out.add(bare.toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }
}
