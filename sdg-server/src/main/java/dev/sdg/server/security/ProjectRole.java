package dev.sdg.server.security;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

import static dev.sdg.server.security.Permission.*;

/**
 * Hierarchical project-scoped RBAC roles enforcing Separation of Duties:
 * <ul>
 *   <li>{@link #VIEWER} — read-only inspection of schemas, rules, runs, and previews</li>
 *   <li>{@link #RUNNER} — executes generation &amp; Copy/Mask jobs and rollbacks, but CANNOT edit rules or weaken PII masking policies</li>
 *   <li>{@link #EDITOR} — edits schema rules, YAML, templates, and PII masking policies, and restores revisions</li>
 *   <li>{@link #PROJECT_ADMIN} — full project ownership including memberships, audit trail, and deletion</li>
 * </ul>
 */
public enum ProjectRole {
    VIEWER(EnumSet.of(
            PROJECT_READ, RUN_READ
    )),
    RUNNER(EnumSet.of(
            PROJECT_READ, RUN_READ,
            RUN_EXECUTE, RUN_COPY_MASK_EXECUTE, RUN_ROLLBACK
    )),
    EDITOR(EnumSet.of(
            PROJECT_READ, RUN_READ,
            RUN_EXECUTE, RUN_COPY_MASK_EXECUTE, RUN_ROLLBACK,
            PROJECT_EDIT, PII_POLICY_EDIT, SCHEMA_EDIT, REVISION_RESTORE
    )),
    PROJECT_ADMIN(EnumSet.allOf(Permission.class));

    private final Set<Permission> permissions;

    ProjectRole(EnumSet<Permission> permissions) {
        this.permissions = Collections.unmodifiableSet(permissions);
    }

    public boolean allows(Permission permission) {
        return permissions.contains(permission);
    }

    public Set<Permission> permissions() {
        return permissions;
    }

    public static ProjectRole higherOf(ProjectRole a, ProjectRole b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.ordinal() >= b.ordinal() ? a : b;
    }

    public static ProjectRole lowerOf(ProjectRole a, ProjectRole b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.ordinal() <= b.ordinal() ? a : b;
    }

    public static ProjectRole parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Role name is required");
        }
        return ProjectRole.valueOf(value.trim().toUpperCase());
    }
}
