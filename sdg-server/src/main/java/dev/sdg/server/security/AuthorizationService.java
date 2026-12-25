package dev.sdg.server.security;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.storage.AuditStore;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Single authoritative Policy Enforcement Point (PEP) for project RBAC, global admin checks,
 * API token scoping, and PII Separation of Duties.
 */
@Service
public class AuthorizationService {

    private final SdgProperties props;
    private final SecurityRepository securityRepo;
    private final AuditStore auditStore;

    public AuthorizationService(
            SdgProperties props,
            SecurityRepository securityRepo,
            AuditStore auditStore
    ) {
        this.props = props;
        this.securityRepo = securityRepo;
        this.auditStore = auditStore;
    }

    public SdgPrincipal currentPrincipal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof SdgPrincipal p) {
            return p;
        }
        if (props.auth().isNone()) {
            return SdgPrincipal.openLocalAdmin();
        }
        throw new SecurityException("Authentication required.");
    }

    public Optional<SdgPrincipal> currentPrincipalOptional() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof SdgPrincipal p) {
            return Optional.of(p);
        }
        if (props.auth().isNone()) {
            return Optional.of(SdgPrincipal.openLocalAdmin());
        }
        return Optional.empty();
    }

    public Optional<ProjectRole> effectiveRole(SdgPrincipal principal, String projectName) {
        if (props.auth().isNone()) {
            return Optional.of(ProjectRole.PROJECT_ADMIN);
        }
        if (principal.authMethod() == SdgPrincipal.AuthMethod.API_TOKEN) {
            if (principal.tokenProjectScope() != null
                    && !principal.tokenProjectScope().isBlank()
                    && !principal.tokenProjectScope().equalsIgnoreCase(projectName)) {
                return Optional.empty();
            }
            return Optional.ofNullable(principal.tokenRole());
        }
        if (principal.appAdmin()) {
            return Optional.of(ProjectRole.PROJECT_ADMIN);
        }
        // 100% DB-driven visibility: every non-APP_ADMIN user only sees projects granted in sdg_project_memberships
        return securityRepo.resolveEffectiveRole(principal, projectName);
    }

    public boolean canAccessAdminPortal(SdgPrincipal principal) {
        if (props.auth().isNone() || principal.appAdmin()) return true;
        return !securityRepo.listAdministeredProjects(principal).isEmpty();
    }

    public boolean canManageApiTokens(SdgPrincipal principal) {
        if (props.auth().isNone() || principal.appAdmin()) return true;
        if (principal.authMethod() == SdgPrincipal.AuthMethod.API_TOKEN) return false;
        // Viewers cannot mint CI/CD API tokens; any user who is RUNNER+ on at least one project can
        for (String proj : securityRepo.listMemberProjects(principal)) {
            Optional<ProjectRole> r = securityRepo.resolveEffectiveRole(principal, proj);
            if (r.isPresent() && r.get().allows(Permission.RUN_EXECUTE)) {
                return true;
            }
        }
        return false;
    }

    public boolean hasPermission(String projectName, Permission permission) {
        if (props.auth().isNone()) return true;
        SdgPrincipal principal = currentPrincipal();
        return effectiveRole(principal, projectName)
                .map(r -> r.allows(permission))
                .orElse(false);
    }

    public void requirePermission(String projectName, Permission permission) {
        if (props.auth().isNone()) return;
        SdgPrincipal principal = currentPrincipal();
        Optional<ProjectRole> role = effectiveRole(principal, projectName);
        if (role.isEmpty() || !role.get().allows(permission)) {
            auditStore.record(
                    principal.userId(), principal.email(), "ACCESS_DENIED", projectName, null,
                    Map.of("requiredPermission", permission.name(),
                            "effectiveRole", role.map(Enum::name).orElse("NONE"))
            );
            throw new SecurityException("Access denied: requires " + permission.name()
                    + " on project '" + projectName + "' (your role: "
                    + role.map(Enum::name).orElse("NONE") + ").");
        }
    }

    public void requireAppAdmin() {
        if (props.auth().isNone()) return;
        SdgPrincipal principal = currentPrincipal();
        if (!principal.appAdmin()) {
            auditStore.record(
                    principal.userId(), principal.email(), "ACCESS_DENIED", null, null,
                    Map.of("requiredRole", "APP_ADMIN")
            );
            throw new SecurityException("Access denied: requires APP_ADMIN privileges.");
        }
    }

    public boolean canCreateProject(SdgPrincipal principal) {
        if (props.auth().isNone() || principal.appAdmin()) return true;
        if (principal.authMethod() == SdgPrincipal.AuthMethod.API_TOKEN) {
            return principal.tokenProjectScope() == null
                    && principal.tokenRole() != null
                    && principal.tokenRole().allows(Permission.PROJECT_EDIT);
        }
        Set<String> memberProjects = securityRepo.listMemberProjects(principal);
        if (!memberProjects.isEmpty()) {
            for (String proj : memberProjects) {
                Optional<ProjectRole> r = securityRepo.resolveEffectiveRole(principal, proj);
                if (r.isPresent() && r.get().allows(Permission.PROJECT_EDIT)) {
                    return true;
                }
            }
            return false;
        }
        Set<String> effectiveGroups = new LinkedHashSet<>(principal.normalizedGroups());
        effectiveGroups.addAll(securityRepo.findTeamsForEmail(principal.email()));
        if (effectiveGroups.contains("sdg-auditors") && effectiveGroups.size() <= 2) {
            return false;
        }
        return true;
    }

    public void requireCreateProject() {
        if (props.auth().isNone()) return;
        SdgPrincipal principal = currentPrincipal();
        if (!canCreateProject(principal)) {
            throw new SecurityException("Access denied: Viewer accounts cannot create projects.");
        }
    }

    /**
     * Enforces PII Separation of Duties:
     * <ul>
     *   <li>Callers with {@link Permission#PII_POLICY_EDIT} ({@code EDITOR}, {@code PROJECT_ADMIN}, {@code APP_ADMIN})
     *       may customize masking strategies for a run.</li>
     *   <li>{@code RUNNER} callers may execute Copy &amp; Mask jobs, <b>but may NEVER remove or omit</b> any
     *       column mandated by the project's saved PII masking policy.</li>
     * </ul>
     */
    public void enforcePiiSeparationOfDuties(
            String projectName,
            ProjectConfig savedConfig,
            Map<String, Map<String, DataMasker.MaskStrategy>> requestedMasksByTable
    ) {
        requirePermission(projectName, Permission.RUN_COPY_MASK_EXECUTE);
        if (props.auth().isNone()) return;
        SdgPrincipal principal = currentPrincipal();
        Optional<ProjectRole> role = effectiveRole(principal, projectName);
        if (role.isPresent() && role.get().allows(Permission.PII_POLICY_EDIT)) {
            return;
        }

        // RUNNER without PII_POLICY_EDIT: only null (no override) is safe because saved policy is used.
        // An explicit empty map {} or partial map would drop/weaken saved masks and MUST be rejected.
        if (requestedMasksByTable == null) {
            return;
        }

        Map<String, Map<String, DataMasker.MaskStrategy>> savedPolicy =
                savedConfig != null && savedConfig.getMasking() != null
                        ? savedConfig.getMasking().getTables()
                        : Map.of();
        if (savedPolicy == null || savedPolicy.isEmpty()) {
            return;
        }

        List<String> weakened = new ArrayList<>();
        for (Map.Entry<String, Map<String, DataMasker.MaskStrategy>> tableEntry : savedPolicy.entrySet()) {
            String table = tableEntry.getKey();
            if (tableEntry.getValue() == null) continue;
            Map<String, DataMasker.MaskStrategy> reqTable = findCaseInsensitive(requestedMasksByTable, table);
            for (Map.Entry<String, DataMasker.MaskStrategy> colEntry : tableEntry.getValue().entrySet()) {
                DataMasker.MaskStrategy savedStrategy = colEntry.getValue();
                if (savedStrategy == null) continue;
                String col = colEntry.getKey();
                DataMasker.MaskStrategy reqStrategy = reqTable != null ? findColCaseInsensitive(reqTable, col) : null;
                if (reqStrategy == null) {
                    weakened.add(table + "." + col + " (removed; saved=" + savedStrategy.name() + ")");
                } else if (reqStrategy != savedStrategy) {
                    weakened.add(table + "." + col + " (changed from " + savedStrategy.name()
                            + " to " + reqStrategy.name() + ")");
                }
            }
        }

        if (!weakened.isEmpty()) {
            auditStore.record(
                    principal.userId(), principal.email(), "PII_POLICY_VIOLATION_BLOCKED", projectName, null,
                    Map.of("role", role.map(Enum::name).orElse("UNKNOWN"), "weakenedColumns", weakened)
            );
            throw new AccessDeniedException(
                    "PII Separation of Duties violation: RUNNER accounts cannot disable, remove, or alter saved PII masking on "
                            + String.join(", ", weakened) + ". Ask an EDITOR or PROJECT_ADMIN to update the policy.");
        }
    }

    public boolean canAccessProject(SdgPrincipal principal, String projectName) {
        return effectiveRole(principal, projectName).isPresent();
    }

    private static Map<String, DataMasker.MaskStrategy> findCaseInsensitive(
            Map<String, Map<String, DataMasker.MaskStrategy>> map, String key
    ) {
        for (Map.Entry<String, Map<String, DataMasker.MaskStrategy>> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }

    private static DataMasker.MaskStrategy findColCaseInsensitive(
            Map<String, DataMasker.MaskStrategy> map, String col
    ) {
        for (Map.Entry<String, DataMasker.MaskStrategy> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(col)) return e.getValue();
        }
        return null;
    }
}
