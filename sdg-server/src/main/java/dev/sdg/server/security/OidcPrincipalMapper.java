package dev.sdg.server.security;

import dev.sdg.server.SdgProperties;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Maps standard OIDC / JWT claims from Keycloak, Microsoft Entra ID, Okta, Google, or a Reusable
 * BFF Gateway into a unified {@link SdgPrincipal}, performing JIT first-login provisioning in
 * {@link SecurityRepository}.
 */
@Component
public class OidcPrincipalMapper {

    private final SdgProperties props;
    private final SecurityRepository securityRepo;

    public OidcPrincipalMapper(SdgProperties props, SecurityRepository securityRepo) {
        this.props = props;
        this.securityRepo = securityRepo;
    }

    public SdgPrincipal mapClaims(Map<String, Object> claims, SdgPrincipal.AuthMethod method) {
        SdgProperties.OidcProperties oidc = props.auth().oidc();

        String issuer = firstNonBlank(asString(claims.get("iss")), oidc.issuerUri(), "oidc");
        String subject = firstNonBlank(
                asString(claims.get("sub")),
                asString(claims.get("oid")),
                asString(claims.get("email")),
                "unknown"
        );
        String email = firstNonBlank(
                asString(claims.get("email")),
                asString(claims.get("preferred_username")),
                asString(claims.get("upn")),
                subject
        ).toLowerCase(Locale.ROOT);
        String displayName = firstNonBlank(
                asString(claims.get("name")),
                combineName(asString(claims.get("given_name")), asString(claims.get("family_name"))),
                email
        );

        Set<String> groups = extractStringSet(claims.get(oidc.groupsClaim()));
        Set<String> roles = new LinkedHashSet<>(extractStringSet(claims.get(oidc.rolesClaim())));

        // Support Keycloak's nested realm_access.roles claim automatically
        Object realmAccess = claims.get("realm_access");
        if (realmAccess instanceof Map<?, ?> raMap) {
            roles.addAll(extractStringSet(raMap.get("roles")));
        }

        boolean appAdmin = isAppAdmin(email, groups, roles, oidc);

        SecurityRepository.UserRecord provisioned = securityRepo.upsertUserOnLogin(
                issuer, subject, email, displayName, appAdmin
        );

        return new SdgPrincipal(
                provisioned.userId(),
                provisioned.issuer(),
                provisioned.subject(),
                provisioned.email(),
                provisioned.displayName(),
                provisioned.appAdmin(),
                groups,
                method,
                null,
                null
        );
    }

    private static boolean isAppAdmin(
            String email,
            Set<String> groups,
            Set<String> roles,
            SdgProperties.OidcProperties oidc
    ) {
        for (String adminEmail : oidc.adminEmails()) {
            if (adminEmail != null && !adminEmail.isBlank() && adminEmail.trim().equalsIgnoreCase(email)) {
                return true;
            }
        }
        Set<String> lowerRoles = new HashSet<>();
        roles.forEach(r -> lowerRoles.add(r.toLowerCase(Locale.ROOT)));
        for (String ar : oidc.adminRoles()) {
            if (ar != null && lowerRoles.contains(ar.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        Set<String> lowerGroups = new HashSet<>();
        for (String g : groups) {
            String t = g.trim().toLowerCase(Locale.ROOT);
            lowerGroups.add(t);
            if (t.startsWith("/")) lowerGroups.add(t.substring(1));
        }
        for (String ag : oidc.adminGroups()) {
            if (ag == null) continue;
            String t = ag.trim().toLowerCase(Locale.ROOT);
            String bare = t.startsWith("/") ? t.substring(1) : t;
            if (lowerGroups.contains(t) || lowerGroups.contains(bare)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> extractStringSet(Object raw) {
        if (raw == null) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                if (item != null && !item.toString().isBlank()) {
                    out.add(item.toString().trim());
                }
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split(",")) {
                if (!part.isBlank()) out.add(part.trim());
            }
        }
        return out;
    }

    private static String asString(Object o) {
        return o == null ? null : o.toString().trim();
    }

    private static String combineName(String first, String last) {
        if (first != null && !first.isBlank() && last != null && !last.isBlank()) {
            return first + " " + last;
        }
        return first != null && !first.isBlank() ? first : last;
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) return c;
        }
        return "";
    }
}
