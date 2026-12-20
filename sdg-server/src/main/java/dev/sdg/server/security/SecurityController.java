package dev.sdg.server.security;

import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.MetaSchemaDdlExporter;
import dev.sdg.server.storage.PageResponse;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * REST endpoints for authentication status, Dev Role Switcher, project RBAC memberships
 * (User &amp; Group principals), Scoped Admin Portal (both {@code APP_ADMIN} and {@code PROJECT_ADMIN}),
 * user directory, and Scoped CI/CD API tokens.
 */
@RestController
@RequestMapping("/api")
public class SecurityController {

    private final SdgProperties props;
    private final SecurityRepository securityRepo;
    private final AuthorizationService authz;
    private final AuditStore auditStore;
    private final WorkspaceService workspaceService;
    private final ServerSecretService secretService;

    public SecurityController(
            SdgProperties props,
            SecurityRepository securityRepo,
            AuthorizationService authz,
            AuditStore auditStore,
            WorkspaceService workspaceService,
            ServerSecretService secretService
    ) {
        this.props = props;
        this.securityRepo = securityRepo;
        this.authz = authz;
        this.auditStore = auditStore;
        this.workspaceService = workspaceService;
        this.secretService = secretService;
    }

    @GetMapping("/v1/secrets/providers")
    public ServerSecretService.SecretProvidersResponse secretProviders() {
        return secretService.describeProviders();
    }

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

    @GetMapping("/auth/me")
    public AuthMeResponse me() {
        SdgProperties.AuthProperties auth = props.auth();
        Optional<SdgPrincipal> principalOpt = authz.currentPrincipalOptional();

        UserInfo userInfo = principalOpt.map(this::toUserInfo).orElse(null);

        String loginUrl = auth.isOidc() ? "/oauth2/authorization/" + SecurityConfig.OIDC_REGISTRATION_ID : null;
        String logoutUrl = auth.isOidc() ? "/api/auth/logout" : null;
        List<DevPersonas.DevPersona> personas = auth.isDev() ? DevPersonas.ALL : List.of();

        return new AuthMeResponse(
                userInfo != null,
                auth.mode(),
                props.appName(),
                auth.oidc().providerName(),
                loginUrl,
                logoutUrl,
                userInfo,
                personas
        );
    }

    @PostMapping("/auth/dev-switch")
    public AuthMeResponse switchDevPersona(
            @RequestBody DevSwitchRequest req,
            HttpServletRequest httpRequest,
            HttpServletResponse response
    ) {
        if (!props.auth().isDev()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Dev role switcher is only available when SDG_AUTH_MODE=dev.");
        }
        DevPersonas.DevPersona persona = DevPersonas.find(req.persona())
                .orElseThrow(() -> new IllegalArgumentException("Unknown dev persona: " + req.persona()));

        Cookie cookie = new Cookie(DevPersonaFilter.COOKIE_NAME, persona.email());
        cookie.setPath("/");
        cookie.setHttpOnly(true);
        cookie.setSecure(httpRequest.isSecure());
        cookie.setMaxAge(60 * 60 * 24 * 7);
        response.addCookie(cookie);

        SecurityRepository.UserRecord provisioned = securityRepo.upsertUserOnLogin(
                "dev-switcher", persona.id(), persona.email(), persona.displayName(), persona.appAdmin()
        );
        SdgPrincipal principal = new SdgPrincipal(
                provisioned.userId(), provisioned.issuer(), provisioned.subject(),
                provisioned.email(), provisioned.displayName(), provisioned.appAdmin(),
                persona.groups(), SdgPrincipal.AuthMethod.DEV_SWITCHER, null, null
        );

        return new AuthMeResponse(
                true,
                props.auth().mode(),
                props.appName(),
                props.auth().oidc().providerName(),
                null,
                null,
                toUserInfo(principal),
                DevPersonas.ALL
        );
    }

    /**
     * Scoped Admin Portal overview:
     * <ul>
     *   <li>{@code APP_ADMIN}: all projects, full users directory (with APP_ADMIN toggle), global audit log, all API tokens</li>
     *   <li>{@code PROJECT_ADMIN}: ONLY projects they administer, user directory for member autocomplete, audit log for their projects, and their own API tokens</li>
     * </ul>
     */
    @GetMapping("/admin/overview")
    public AdminOverviewResponse adminOverview() throws IOException {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!authz.canAccessAdminPortal(caller)) {
            throw new SecurityException("Access denied: Admin Portal requires APP_ADMIN or PROJECT_ADMIN on at least one project.");
        }
        boolean isGlobalAdmin = props.auth().isNone() || caller.appAdmin();

        List<ApiDtos.WorkspaceSummary> allAccessible = workspaceService.listWorkspaces();
        List<AdminProjectRow> administered = new ArrayList<>();
        Set<String> administeredNames = new HashSet<>();
        for (ApiDtos.WorkspaceSummary ws : allAccessible) {
            boolean canAdminThis = isGlobalAdmin
                    || (ws.myPermissions() != null && ws.myPermissions().contains(Permission.MEMBERSHIP_MANAGE.name()));
            if (!canAdminThis) continue;
            List<SecurityRepository.MembershipRecord> members = securityRepo.listMemberships(ws.name());
            administeredNames.add(ws.name());
            administered.add(new AdminProjectRow(
                    ws.name(),
                    ws.dialect().name(),
                    ws.tableCount(),
                    ws.dataSourceCount(),
                    ws.version(),
                    ws.sample(),
                    ws.myRole(),
                    members.size(),
                    members
            ));
        }

        List<SecurityRepository.TeamRecord> teams = securityRepo.listTeams();
        List<SecurityRepository.MembershipRecord> allMemberships = securityRepo.listAllMemberships();
        List<EnrichedUserRow> users = enrichUsers(securityRepo.listUsers(), teams, allMemberships);

        List<AuditStore.AuditEvent> auditEvents;
        if (isGlobalAdmin) {
            auditEvents = auditStore.listRecent(null, 150);
        } else {
            auditEvents = auditStore.listRecent(null, 300).stream()
                    .filter(ev -> ev.projectName() != null && administeredNames.contains(ev.projectName()))
                    .limit(100)
                    .toList();
        }

        List<SecurityRepository.ApiTokenRecord> tokens = isGlobalAdmin
                ? securityRepo.listApiTokens(null)
                : securityRepo.listApiTokens(caller.userId());

        return new AdminOverviewResponse(
                isGlobalAdmin,
                workspaceService.storageMode(),
                workspaceService.storageEngineLabel(),
                administered,
                users,
                teams,
                auditEvents,
                tokens,
                buildRoleCapabilities()
        );
    }

    // ---- Enterprise-Scale Paginated Admin Portal APIs (1,000+ users, 30+ teams, 100+ projects) ----

    @GetMapping("/admin/summary")
    public AdminSummaryResponse adminSummary() throws IOException {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!authz.canAccessAdminPortal(caller)) {
            throw new SecurityException("Access denied: Admin Portal requires APP_ADMIN or PROJECT_ADMIN.");
        }
        boolean isGlobalAdmin = props.auth().isNone() || caller.appAdmin();
        List<ApiDtos.WorkspaceSummary> allAccessible = workspaceService.listWorkspaces();
        Set<String> administeredNames = new LinkedHashSet<>();
        for (ApiDtos.WorkspaceSummary ws : allAccessible) {
            boolean canAdminThis = isGlobalAdmin
                    || (ws.myPermissions() != null && ws.myPermissions().contains(Permission.MEMBERSHIP_MANAGE.name()));
            if (canAdminThis) administeredNames.add(ws.name());
        }
        long teamCount = isGlobalAdmin ? securityRepo.countTeams() : 0L;
        long userCount = isGlobalAdmin ? securityRepo.countUsers() : 0L;
        long auditCount = auditStore.countEvents(isGlobalAdmin ? null : administeredNames);
        long activeTokens = (isGlobalAdmin
                ? securityRepo.listApiTokens(null)
                : securityRepo.listApiTokens(caller.userId()))
                .stream().filter(t -> t.revokedAt() == null).count();

        return new AdminSummaryResponse(
                isGlobalAdmin,
                workspaceService.storageMode(),
                workspaceService.storageEngineLabel(),
                props.metaDb().migrationMode(),
                administeredNames.size(),
                allAccessible.size(),
                teamCount,
                userCount,
                auditCount,
                activeTokens,
                buildRoleCapabilities()
        );
    }

    @GetMapping("/admin/projects")
    public PageResponse<AdminProjectSummaryRow> adminProjectsPage(
            @RequestParam(name = "q", required = false, defaultValue = "") String q,
            @RequestParam(name = "dialect", required = false, defaultValue = "ALL") String dialect,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "10") int size
    ) throws IOException {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!authz.canAccessAdminPortal(caller)) {
            throw new SecurityException("Access denied: Admin Portal requires APP_ADMIN or PROJECT_ADMIN.");
        }
        boolean isGlobalAdmin = props.auth().isNone() || caller.appAdmin();
        String query = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        String dialectFilter = dialect == null ? "ALL" : dialect.trim().toUpperCase(Locale.ROOT);

        List<AdminProjectSummaryRow> matching = new ArrayList<>();
        for (ApiDtos.WorkspaceSummary ws : workspaceService.listWorkspaces()) {
            boolean canAdminThis = isGlobalAdmin
                    || (ws.myPermissions() != null && ws.myPermissions().contains(Permission.MEMBERSHIP_MANAGE.name()));
            if (!canAdminThis) continue;
            if (!query.isEmpty() && !ws.name().toLowerCase(Locale.ROOT).contains(query)) continue;
            if (!"ALL".equals(dialectFilter) && !ws.dialect().name().equalsIgnoreCase(dialectFilter)) continue;

            List<SecurityRepository.MembershipRecord> members = securityRepo.listMemberships(ws.name());
            int teamCnt = (int) members.stream().filter(m -> m.principalType() == SecurityRepository.PrincipalType.GROUP).count();
            int userCnt = members.size() - teamCnt;
            matching.add(new AdminProjectSummaryRow(
                    ws.name(),
                    ws.dialect().name(),
                    ws.tableCount(),
                    ws.dataSourceCount(),
                    ws.version(),
                    ws.sample(),
                    ws.myRole(),
                    teamCnt,
                    userCnt,
                    members.size()
            ));
        }
        return PageResponse.sliceList(matching, page, size);
    }

    @GetMapping("/admin/teams")
    public PageResponse<SecurityRepository.TeamSummaryRecord> adminTeamsPage(
            @RequestParam(name = "q", required = false, defaultValue = "") String q,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "10") int size
    ) {
        authz.requireAppAdmin();
        return securityRepo.listTeamsPage(q, page, size);
    }

    @GetMapping("/admin/teams/{teamName}/members")
    public TeamDetailPageResponse adminTeamMembersPage(
            @PathVariable String teamName,
            @RequestParam(name = "q", required = false, defaultValue = "") String q,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "15") int size
    ) {
        authz.requireAppAdmin();
        SecurityRepository.TeamRecord team = securityRepo.findTeam(teamName)
                .orElseThrow(() -> new NoSuchElementException("Team not found: " + teamName));
        PageResponse<String> membersPage = securityRepo.listTeamMembersPage(team.teamName(), q, page, size);
        List<TeamProjectBinding> bound = securityRepo.listAllMemberships().stream()
                .filter(m -> m.principalType() == SecurityRepository.PrincipalType.GROUP
                        && m.principalId().equalsIgnoreCase(team.teamName()))
                .map(m -> new TeamProjectBinding(m.projectName(), m.role().name()))
                .sorted(Comparator.comparing(TeamProjectBinding::projectName))
                .toList();
        return new TeamDetailPageResponse(
                team.teamName(), team.description(), team.createdBy(), team.createdAt(), membersPage, bound
        );
    }

    @GetMapping("/admin/users")
    public PageResponse<AdminUserSummaryRow> adminUsersPage(
            @RequestParam(name = "q", required = false, defaultValue = "") String q,
            @RequestParam(name = "filter", required = false, defaultValue = "ALL") String filter,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "15") int size
    ) {
        authz.requireAppAdmin();
        String flt = filter == null ? "ALL" : filter.trim().toUpperCase(Locale.ROOT);
        List<SecurityRepository.TeamRecord> allTeams = securityRepo.listTeams();
        List<SecurityRepository.MembershipRecord> allMemberships = securityRepo.listAllMemberships();

        // Fast SQL-paginated path for ALL and APP_ADMIN filters (true SQL COUNT + LIMIT/OFFSET)
        if ("ALL".equals(flt) || "APP_ADMIN".equals(flt)) {
            PageResponse<SecurityRepository.UserRecord> rawPage = securityRepo.listUsersPage(
                    q, "APP_ADMIN".equals(flt) ? Boolean.TRUE : null, page, size
            );
            List<EnrichedUserRow> enriched = enrichUsers(rawPage.items(), allTeams, allMemberships);
            List<AdminUserSummaryRow> summaries = enriched.stream()
                    .map(u -> new AdminUserSummaryRow(
                            u.userId(), u.issuer(), u.email(), u.displayName(), u.appAdmin(), u.lastLoginAt(),
                            u.teams().size(), u.appAdmin() ? -1 : u.projectRoles().size()
                    ))
                    .toList();
            return new PageResponse<>(summaries, rawPage.page(), rawPage.size(), rawPage.totalElements(), rawPage.totalPages());
        }

        // ASSIGNED / UNASSIGNED filters require computing effective project count across DB teams + direct grants
        String query = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        List<EnrichedUserRow> allEnriched = enrichUsers(securityRepo.listUsers(), allTeams, allMemberships);
        List<AdminUserSummaryRow> filtered = allEnriched.stream()
                .filter(u -> query.isEmpty()
                        || u.email().toLowerCase(Locale.ROOT).contains(query)
                        || u.displayName().toLowerCase(Locale.ROOT).contains(query))
                .filter(u -> {
                    boolean hasAccess = u.appAdmin() || !u.projectRoles().isEmpty();
                    return "ASSIGNED".equals(flt) ? hasAccess : !hasAccess;
                })
                .map(u -> new AdminUserSummaryRow(
                        u.userId(), u.issuer(), u.email(), u.displayName(), u.appAdmin(), u.lastLoginAt(),
                        u.teams().size(), u.appAdmin() ? -1 : u.projectRoles().size()
                ))
                .toList();
        return PageResponse.sliceList(filtered, page, size);
    }

    @GetMapping("/admin/users/{userId}")
    public EnrichedUserRow adminUserDetail(@PathVariable String userId) {
        authz.requireAppAdmin();
        SecurityRepository.UserRecord u = securityRepo.findUserById(userId)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + userId));
        return enrichUsers(List.of(u), securityRepo.listTeams(), securityRepo.listAllMemberships()).getFirst();
    }

    @GetMapping("/admin/audit")
    public PageResponse<AuditStore.AuditEvent> adminAuditPage(
            @RequestParam(name = "q", required = false, defaultValue = "") String q,
            @RequestParam(name = "category", required = false, defaultValue = "ALL") String category,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "15") int size
    ) throws IOException {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!authz.canAccessAdminPortal(caller)) {
            throw new SecurityException("Access denied: Admin Portal requires APP_ADMIN or PROJECT_ADMIN.");
        }
        boolean isGlobalAdmin = props.auth().isNone() || caller.appAdmin();
        Set<String> allowedProjects = null;
        if (!isGlobalAdmin) {
            allowedProjects = new LinkedHashSet<>();
            for (ApiDtos.WorkspaceSummary ws : workspaceService.listWorkspaces()) {
                if (ws.myPermissions() != null && ws.myPermissions().contains(Permission.MEMBERSHIP_MANAGE.name())) {
                    allowedProjects.add(ws.name());
                }
            }
        }
        return auditStore.searchPage(allowedProjects, q, category, page, size);
    }

    @GetMapping("/admin/tokens")
    public List<SecurityRepository.ApiTokenRecord> adminTokens() {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!authz.canAccessAdminPortal(caller)) {
            throw new SecurityException("Access denied: Admin Portal requires APP_ADMIN or PROJECT_ADMIN.");
        }
        boolean isGlobalAdmin = props.auth().isNone() || caller.appAdmin();
        return isGlobalAdmin
                ? securityRepo.listApiTokens(null)
                : securityRepo.listApiTokens(caller.userId());
    }

    @GetMapping(value = "/admin/meta-ddl", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> exportMetaDdl(
            @RequestParam(name = "dialect", defaultValue = "postgresql") String dialect,
            @RequestParam(name = "schema", required = false) String schema
    ) throws Exception {
        authz.requireAppAdmin();
        String sql = MetaSchemaDdlExporter.exportSql(dialect, schema);
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"sdg-meta-" + dialect.toLowerCase(Locale.ROOT) + ".sql\"")
                .body(sql);
    }

    @PutMapping("/admin/users/{userId}/app-admin")
    public SecurityRepository.UserRecord setUserAppAdmin(
            @PathVariable String userId,
            @RequestBody UpdateAppAdminRequest req
    ) {
        authz.requireAppAdmin();
        SdgPrincipal caller = authz.currentPrincipal();
        if (!req.appAdmin() && caller.userId().equals(userId)) {
            throw new IllegalArgumentException("You cannot demote your own APP_ADMIN role.");
        }
        if (!req.appAdmin()) {
            long adminCount = securityRepo.listUsers().stream().filter(SecurityRepository.UserRecord::appAdmin).count();
            if (adminCount <= 1) {
                throw new IllegalArgumentException("Cannot demote the last remaining APP_ADMIN.");
            }
        }
        SecurityRepository.UserRecord updated = securityRepo.setUserAppAdmin(userId, req.appAdmin());
        auditStore.record(
                caller.userId(), caller.email(),
                req.appAdmin() ? "USER_APP_ADMIN_GRANTED" : "USER_APP_ADMIN_REVOKED",
                null, null,
                Map.of("targetUserId", updated.userId(), "targetEmail", updated.email())
        );
        return updated;
    }

    @GetMapping("/users")
    public List<SecurityRepository.UserRecord> listUsers() {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!props.auth().isNone() && !authz.canAccessAdminPortal(caller)) {
            throw new SecurityException("Access denied: requires APP_ADMIN or PROJECT_ADMIN.");
        }
        return securityRepo.listUsers();
    }

    // ---- Internal SDG Teams / Groups (works even when Entra ID emits zero group/role claims) ----

    @GetMapping("/teams")
    public List<SecurityRepository.TeamRecord> listTeams() {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!props.auth().isNone() && !authz.canAccessAdminPortal(caller)) {
            throw new SecurityException("Access denied: requires APP_ADMIN or PROJECT_ADMIN.");
        }
        return securityRepo.listTeams();
    }

    @PostMapping("/teams")
    public SecurityRepository.TeamRecord createTeam(@RequestBody CreateTeamRequest req) {
        authz.requireAppAdmin();
        SdgPrincipal caller = authz.currentPrincipal();
        SecurityRepository.TeamRecord created = securityRepo.createTeam(
                req.teamName(), req.description(), caller.actorLabel()
        );
        auditStore.record(
                caller.userId(), caller.email(), "TEAM_CREATE", null, null,
                Map.of("teamName", created.teamName())
        );
        return created;
    }

    @DeleteMapping("/teams/{teamName}")
    public Map<String, String> deleteTeam(@PathVariable String teamName) {
        authz.requireAppAdmin();
        SdgPrincipal caller = authz.currentPrincipal();
        securityRepo.deleteTeam(teamName);
        auditStore.record(
                caller.userId(), caller.email(), "TEAM_DELETE", null, null,
                Map.of("teamName", teamName)
        );
        return Map.of("deleted", teamName);
    }

    @PostMapping("/teams/{teamName}/members")
    public SecurityRepository.TeamRecord addTeamMember(
            @PathVariable String teamName,
            @RequestBody TeamMemberRequest req
    ) {
        authz.requireAppAdmin();
        SdgPrincipal caller = authz.currentPrincipal();
        SecurityRepository.TeamRecord updated = securityRepo.addTeamMember(
                teamName, req.email(), caller.actorLabel()
        );
        auditStore.record(
                caller.userId(), caller.email(), "TEAM_MEMBER_ADDED", null, null,
                Map.of("teamName", updated.teamName(), "email", req.email())
        );
        return updated;
    }

    @DeleteMapping("/teams/{teamName}/members")
    public SecurityRepository.TeamRecord removeTeamMember(
            @PathVariable String teamName,
            @RequestParam("email") String email
    ) {
        authz.requireAppAdmin();
        SdgPrincipal caller = authz.currentPrincipal();
        SecurityRepository.TeamRecord updated = securityRepo.removeTeamMember(teamName, email);
        auditStore.record(
                caller.userId(), caller.email(), "TEAM_MEMBER_REMOVED", null, null,
                Map.of("teamName", updated.teamName(), "email", email)
        );
        return updated;
    }

    @GetMapping("/v1/projects/{name}/memberships")
    public Map<String, Object> listProjectMemberships(@PathVariable String name) {
        String safe = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.PROJECT_READ);
        SdgPrincipal caller = authz.currentPrincipal();
        ProjectRole myRole = authz.effectiveRole(caller, safe).orElse(ProjectRole.VIEWER);
        return Map.of(
                "project", safe,
                "myRole", myRole.name(),
                "canManage", myRole.allows(Permission.MEMBERSHIP_MANAGE),
                "memberships", securityRepo.listMemberships(safe),
                "roleCapabilities", buildRoleCapabilities()
        );
    }

    @PostMapping("/v1/projects/{name}/memberships")
    public SecurityRepository.MembershipRecord grantMembership(
            @PathVariable String name,
            @RequestBody UpsertMembershipRequest req
    ) {
        String safe = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.MEMBERSHIP_MANAGE);
        if (req.principalType() == null || req.principalId() == null || req.principalId().isBlank() || req.role() == null) {
            throw new IllegalArgumentException("principalType, principalId, and role are required");
        }
        SdgPrincipal caller = authz.currentPrincipal();

        // Last-PROJECT_ADMIN guard when downgrading an existing PROJECT_ADMIN (non-APP_ADMIN caller)
        if (!caller.appAdmin() && req.role() != ProjectRole.PROJECT_ADMIN) {
            String norm = JdbcSecurityRepository.normalizePrincipalId(req.principalType(), req.principalId());
            boolean downgradingAdmin = securityRepo.listMemberships(safe).stream()
                    .anyMatch(m -> m.principalType() == req.principalType()
                            && m.principalId().equalsIgnoreCase(norm)
                            && m.role() == ProjectRole.PROJECT_ADMIN);
            if (downgradingAdmin && securityRepo.countProjectAdmins(safe) <= 1) {
                throw new IllegalArgumentException(
                        "Cannot downgrade the last PROJECT_ADMIN on '" + safe + "'. Assign another PROJECT_ADMIN first.");
            }
        }

        SecurityRepository.MembershipRecord saved = securityRepo.upsertMembership(
                safe, req.principalType(), req.principalId(), req.role(), caller.actorLabel()
        );
        auditStore.record(
                caller.userId(), caller.email(), "MEMBERSHIP_GRANTED", safe, null,
                Map.of("principalType", saved.principalType().name(),
                        "principalId", saved.principalId(),
                        "role", saved.role().name())
        );
        return saved;
    }

    @DeleteMapping("/v1/projects/{name}/memberships/{membershipId}")
    public void revokeMembership(@PathVariable String name, @PathVariable String membershipId) {
        String safe = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.MEMBERSHIP_MANAGE);
        SdgPrincipal caller = authz.currentPrincipal();

        // Last-PROJECT_ADMIN guard
        if (!caller.appAdmin()) {
            boolean removingAdmin = securityRepo.listMemberships(safe).stream()
                    .anyMatch(m -> m.membershipId().equals(membershipId) && m.role() == ProjectRole.PROJECT_ADMIN);
            if (removingAdmin && securityRepo.countProjectAdmins(safe) <= 1) {
                throw new IllegalArgumentException(
                        "Cannot remove the last PROJECT_ADMIN on '" + safe + "'. Assign another PROJECT_ADMIN first.");
            }
        }

        securityRepo.deleteMembership(safe, membershipId);
        auditStore.record(
                caller.userId(), caller.email(), "MEMBERSHIP_REVOKED", safe, null,
                Map.of("membershipId", membershipId)
        );
    }

    @GetMapping("/tokens")
    public List<SecurityRepository.ApiTokenRecord> listApiTokens() {
        SdgPrincipal caller = authz.currentPrincipal();
        if (props.auth().isNone() || caller.appAdmin()) {
            return securityRepo.listApiTokens(null);
        }
        return securityRepo.listApiTokens(caller.userId());
    }

    @PostMapping("/tokens")
    public SecurityRepository.CreatedApiToken createApiToken(@RequestBody CreateApiTokenRequest req) {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!props.auth().isNone() && !authz.canManageApiTokens(caller)) {
            throw new SecurityException("Viewer accounts cannot mint CI/CD API tokens.");
        }
        if (req.tokenName() == null || req.tokenName().isBlank()) {
            throw new IllegalArgumentException("tokenName is required");
        }
        ProjectRole requestedRole = req.role() != null ? req.role() : ProjectRole.RUNNER;
        String scope = (req.projectScope() != null && !req.projectScope().isBlank())
                ? WorkspaceService.sanitizeWorkspaceName(req.projectScope())
                : null;

        if (!props.auth().isNone() && !caller.appAdmin()) {
            if (scope == null) {
                throw new SecurityException("Only APP_ADMIN can create global (all-project) API tokens.");
            }
            ProjectRole myRole = authz.effectiveRole(caller, scope)
                    .orElseThrow(() -> new SecurityException("Access denied on project '" + scope + "'."));
            if (requestedRole.ordinal() > myRole.ordinal()) {
                throw new SecurityException("Cannot grant role " + requestedRole + " above your role " + myRole + ".");
            }
        }

        Instant expiresAt = (req.expiresInDays() != null && req.expiresInDays() > 0)
                ? Instant.now().plus(Math.min(req.expiresInDays(), 365), ChronoUnit.DAYS)
                : Instant.now().plus(90, ChronoUnit.DAYS);

        SecurityRepository.CreatedApiToken created = securityRepo.createApiToken(
                req.tokenName().trim(), caller.userId(), scope, requestedRole, expiresAt
        );
        auditStore.record(
                caller.userId(), caller.email(), "API_TOKEN_CREATED", scope, null,
                Map.of("tokenId", created.token().tokenId(),
                        "tokenName", created.token().tokenName(),
                        "role", created.token().role().name())
        );
        return created;
    }

    @DeleteMapping("/tokens/{tokenId}")
    public void revokeApiToken(@PathVariable String tokenId) {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!props.auth().isNone() && !caller.appAdmin()) {
            boolean owns = securityRepo.listApiTokens(caller.userId()).stream()
                    .anyMatch(t -> t.tokenId().equals(tokenId));
            if (!owns) {
                throw new SecurityException("Access denied: you can only revoke your own API tokens.");
            }
        }
        securityRepo.revokeApiToken(tokenId);
        auditStore.record(
                caller.userId(), caller.email(), "API_TOKEN_REVOKED", null, null,
                Map.of("tokenId", tokenId)
        );
    }

    private List<EnrichedUserRow> enrichUsers(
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

    private UserInfo toUserInfo(SdgPrincipal p) {
        boolean canCreate = authz.canCreateProject(p);
        boolean canAdminPortal = authz.canAccessAdminPortal(p);
        boolean canTokens = authz.canManageApiTokens(p);
        boolean openOrAppAdmin = props.auth().isNone() || p.appAdmin();

        Set<String> effectiveGroups = new LinkedHashSet<>(p.groups());
        effectiveGroups.addAll(securityRepo.findTeamsForEmail(p.email()));

        List<String> globalPerms = new ArrayList<>();
        if (canCreate) globalPerms.add("PROJECT_CREATE");
        if (canAdminPortal) globalPerms.add("ADMIN_PORTAL_ACCESS");
        if (canTokens) globalPerms.add("API_TOKEN_MANAGE");
        if (openOrAppAdmin) {
            globalPerms.add("DRIVER_UPLOAD");
            globalPerms.add("USERS_MANAGE");
            globalPerms.add("GLOBAL_AUDIT_READ");
        }
        return new UserInfo(
                p.userId(),
                p.email(),
                p.displayName(),
                p.appAdmin(),
                Set.copyOf(effectiveGroups),
                p.authMethod().name(),
                canCreate,
                canAdminPortal,
                canTokens,
                List.copyOf(globalPerms)
        );
    }

    private static List<RoleCapabilityRow> buildRoleCapabilities() {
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
