package dev.sdg.server.security;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Built-in local dev personas mirroring the pre-seeded Keycloak {@code sdg-dev} realm users and groups.
 * Strictly active ONLY when {@code SDG_AUTH_MODE=dev}; never enabled in {@code oidc} mode.
 */
public final class DevPersonas {

    public record DevPersona(
            String id,
            String email,
            String displayName,
            String roleBadge,
            String description,
            boolean appAdmin,
            Set<String> groups
    ) {
        public SdgPrincipal toPrincipal() {
            return new SdgPrincipal(
                    id, "dev-switcher", id, email, displayName, appAdmin,
                    groups, SdgPrincipal.AuthMethod.DEV_SWITCHER, null, null
            );
        }
    }

    public static final List<DevPersona> ALL = List.of(
            new DevPersona(
                    "dev-admin", "admin@sdg.local", "Alex Admin", "APP_ADMIN",
                    "Full platform admin — all projects, RBAC, drivers, tokens, and audit logs",
                    true, Set.of("sdg-admins")
            ),
            new DevPersona(
                    "dev-lead", "lead@sdg.local", "Priya Lead", "PROJECT_ADMIN",
                    "Project Admin via group 'sdg-project-leads' — manages project rules, members, and audit",
                    false, Set.of("sdg-project-leads")
            ),
            new DevPersona(
                    "dev-editor", "dev@sdg.local", "Sam Developer", "EDITOR",
                    "Editor via group 'sdg-editors' — edits rules, schemas, YAML, and PII masking policies",
                    false, Set.of("sdg-editors")
            ),
            new DevPersona(
                    "dev-qa", "qa@sdg.local", "Jordan QA", "RUNNER",
                    "Runner via group 'sdg-qa-runners' — runs generate & Copy/Mask, CANNOT weaken PII policies",
                    false, Set.of("sdg-qa-runners")
            ),
            new DevPersona(
                    "dev-auditor", "auditor@sdg.local", "Morgan Auditor", "VIEWER",
                    "Viewer via group 'sdg-auditors' — read-only schema, rules, and run inspection",
                    false, Set.of("sdg-auditors")
            )
    );

    private static final Map<String, DevPersona> BY_EMAIL = ALL.stream()
            .collect(Collectors.toUnmodifiableMap(p -> p.email().toLowerCase(), Function.identity()));

    private static final Map<String, DevPersona> BY_ID = ALL.stream()
            .collect(Collectors.toUnmodifiableMap(p -> p.id().toLowerCase(), Function.identity()));

    private DevPersonas() {}

    public static DevPersona defaultPersona() {
        return ALL.getFirst();
    }

    public static Optional<DevPersona> find(String key) {
        if (key == null || key.isBlank()) return Optional.empty();
        String norm = key.trim().toLowerCase();
        DevPersona p = BY_EMAIL.get(norm);
        return Optional.ofNullable(p != null ? p : BY_ID.get(norm));
    }
}
