package dev.sdg.server.security;

import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.PageResponse;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Shared REST request/response records, role capability metadata, and user-enrichment view builders
 * for the security and Admin Portal controllers.
 */
public final class SecurityDtos {

    private SecurityDtos() {}

    public record AuthMeResponse(
            boolean authenticated,
            String authMode,
            String appName,
            String providerName,
            String loginUrl,
            String logoutUrl,
            UserInfo user,
            List<DevPersonas.DevPersona> devPersonas
    ) {}

    public record UserInfo(
            String userId,
            String email,
            String displayName,
            boolean appAdmin,
            Set<String> groups,
            String authMethod,
            boolean canCreateProject,
            boolean canAccessAdminPortal,
            boolean canManageApiTokens,
            List<String> globalPermissions
    ) {}

    public record DevSwitchRequest(String persona) {}

    public record UpsertMembershipRequest(
            SecurityRepository.PrincipalType principalType,
            String principalId,
            ProjectRole role
    ) {}

    public record CreateApiTokenRequest(
            String tokenName,
            String projectScope,
            ProjectRole role,
            Integer expiresInDays
    ) {}

    public record UpdateAppAdminRequest(boolean appAdmin) {}

    public record CreateTeamRequest(String teamName, String description) {}

    public record TeamMemberRequest(String email) {}

    public record UserProjectRole(String projectName, String role, String source) {}

    public record EnrichedUserRow(
            String userId,
            String issuer,
            String subject,
            String email,
            String displayName,
            boolean appAdmin,
            Instant createdAt,
            Instant lastLoginAt,
            List<String> teams,
            List<UserProjectRole> projectRoles
    ) {}

    public record AdminProjectRow(
            String name,
            String dialect,
            int tableCount,
            int dataSourceCount,
            int version,
            boolean sample,
            String myRole,
            int memberCount,
            List<SecurityRepository.MembershipRecord> memberships
    ) {}

    public record RoleCapabilityRow(
            String role,
            String description,
            List<String> permissions
    ) {}

    public record AdminOverviewResponse(
            boolean isAppAdmin,
            String storageMode,
            String storageEngine,
            List<AdminProjectRow> projects,
            List<EnrichedUserRow> users,
            List<SecurityRepository.TeamRecord> teams,
            List<AuditStore.AuditEvent> auditEvents,
            List<SecurityRepository.ApiTokenRecord> tokens,
            List<RoleCapabilityRow> roleCapabilities
    ) {}

    public record AdminSummaryResponse(
            boolean isAppAdmin,
            String storageMode,
            String storageEngine,
            String migrationMode,
            long projectCount,
            long accessibleProjectCount,
            long teamCount,
            long userCount,
            long auditCount,
            long activeTokenCount,
            List<RoleCapabilityRow> roleCapabilities
    ) {}

    public record AdminProjectSummaryRow(
            String name,
            String dialect,
            int tableCount,
            int dataSourceCount,
            int version,
            boolean sample,
            String myRole,
            int teamCount,
            int userCount,
            int memberCount
    ) {}

    public record AdminUserSummaryRow(
            String userId,
            String issuer,
            String email,
            String displayName,
            boolean appAdmin,
            Instant lastLoginAt,
            int teamCount,
            int projectCount
    ) {}

    public record TeamProjectBinding(String projectName, String role) {}

    public record TeamDetailPageResponse(
            String teamName,
            String description,
            String createdBy,
            Instant createdAt,
            PageResponse<String> members,
            List<TeamProjectBinding> assignedProjects
    ) {}

    static List<EnrichedUserRow> enrichUsers(
            List<SecurityRepository.UserRecord> rawUsers,
            List<SecurityRepository.TeamRecord> teams,
            List<SecurityRepository.MembershipRecord> allMemberships
    ) {
        Map<String, List<String>> teamsByEmail = new HashMap<>();
        for (SecurityRepository.TeamRecord t : teams) {
            for (String m : t.members()) {
                teamsByEmail.computeIfAbsent(m.toLowerCase(Locale.ROOT), _ -> new ArrayList<>()).add(t.teamName());
            }
        }

        List<EnrichedUserRow> out = new ArrayList<>(rawUsers.size());
        for (SecurityRepository.UserRecord u : rawUsers) {
            String normEmail = u.email() != null ? u.email().toLowerCase(Locale.ROOT) : "";
            List<String> userTeams = teamsByEmail.getOrDefault(normEmail, List.of()).stream().sorted().toList();
            Set<String> teamSet = new HashSet<>(userTeams);

            List<UserProjectRole> roles;
            if (u.appAdmin()) {
                roles = List.of(new UserProjectRole("All Projects", "APP_ADMIN", "GLOBAL"));
            } else {
                // Compute highest effective role per project (direct USER grant or GROUP team grant)
                Map<String, ProjectRole> bestRole = new TreeMap<>();
                Map<String, String> bestSource = new HashMap<>();
                for (SecurityRepository.MembershipRecord m : allMemberships) {
                    boolean matches = false;
                    String src = null;
                    if (m.principalType() == SecurityRepository.PrincipalType.USER
                            && m.principalId() != null
                            && m.principalId().equalsIgnoreCase(normEmail)) {
                        matches = true;
                        src = "DIRECT";
                    } else if (m.principalType() == SecurityRepository.PrincipalType.GROUP
                            && m.principalId() != null
                            && teamSet.contains(m.principalId().toLowerCase(Locale.ROOT))) {
                        matches = true;
                        src = "TEAM:" + m.principalId();
                    }
                    if (matches) {
                        ProjectRole prev = bestRole.get(m.projectName());
                        if (prev == null || m.role().ordinal() > prev.ordinal()) {
                            bestRole.put(m.projectName(), m.role());
                            bestSource.put(m.projectName(), src);
                        }
                    }
                }
                roles = bestRole.entrySet().stream()
                        .map(e -> new UserProjectRole(e.getKey(), e.getValue().name(), bestSource.get(e.getKey())))
                        .toList();
            }

            out.add(new EnrichedUserRow(
                    u.userId(), u.issuer(), u.subject(), u.email(), u.displayName(),
                    u.appAdmin(), u.createdAt(), u.lastLoginAt(), userTeams, roles
            ));
        }
        return out;
    }

    static List<RoleCapabilityRow> buildRoleCapabilities() {
        return List.of(
                new RoleCapabilityRow(
                        "VIEWER",
                        "Read-only inspection of schemas, rules, YAML, PII policies, and run history. Cannot edit or execute jobs.",
                        ProjectRole.VIEWER.permissions().stream().map(Enum::name).sorted().toList()
                ),
                new RoleCapabilityRow(
                        "RUNNER",
                        "Executes Generate & Copy/Mask jobs and rollbacks. Cannot edit rules or disable/weaken saved PII masks.",
                        ProjectRole.RUNNER.permissions().stream().map(Enum::name).sorted().toList()
                ),
                new RoleCapabilityRow(
                        "EDITOR",
                        "Full schema, column rule, YAML, template, PII policy editing, revision restore, and job execution.",
                        ProjectRole.EDITOR.permissions().stream().map(Enum::name).sorted().toList()
                ),
                new RoleCapabilityRow(
                        "PROJECT_ADMIN",
                        "Full project ownership: manage Users/Groups (including co-Project Admins), rename/delete project, view Audit Trail, access scoped Admin Portal.",
                        ProjectRole.PROJECT_ADMIN.permissions().stream().map(Enum::name).sorted().toList()
                ),
                new RoleCapabilityRow(
                        "APP_ADMIN",
                        "Global platform administrator: manage all projects, promote/demote APP_ADMIN users, upload JDBC drivers, manage global API tokens & platform audit log.",
                        List.of("ALL_PROJECTS", "USER_APP_ADMIN_MANAGE", "DRIVER_UPLOAD", "GLOBAL_API_TOKENS", "GLOBAL_AUDIT_READ")
                )
        );
    }
}
