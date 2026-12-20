package dev.sdg.server.security;

import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.SecurityDtos.*;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.MetaSchemaDdlExporter;
import dev.sdg.server.storage.PageResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * REST endpoints for the Scoped Admin Portal ({@code /api/admin/**}): overview, summary,
 * paginated projects/teams/users/audit views, scoped API token inspection, global
 * {@code APP_ADMIN} promotion/demotion, and offline DBA metadata DDL export.
 */
@RestController
@RequestMapping("/api/admin")
public class SecurityAdminController {

    private final SdgProperties props;
    private final SecurityRepository securityRepo;
    private final AuthorizationService authz;
    private final AuditStore auditStore;
    private final WorkspaceService workspaceService;

    public SecurityAdminController(
            SdgProperties props,
            SecurityRepository securityRepo,
            AuthorizationService authz,
            AuditStore auditStore,
            WorkspaceService workspaceService
    ) {
        this.props = props;
        this.securityRepo = securityRepo;
        this.authz = authz;
        this.auditStore = auditStore;
        this.workspaceService = workspaceService;
    }

    /**
     * Scoped Admin Portal overview:
     * <ul>
     *   <li>{@code APP_ADMIN}: all projects, full users directory (with APP_ADMIN toggle), global audit log, all API tokens</li>
     *   <li>{@code PROJECT_ADMIN}: ONLY projects they administer, user directory for member autocomplete, audit log for their projects, and their own API tokens</li>
     * </ul>
     */
    @GetMapping("/overview")
    public AdminOverviewResponse adminOverview() throws IOException {
        SdgPrincipal caller = requireAdminPortalCaller(
                "Access denied: Admin Portal requires APP_ADMIN or PROJECT_ADMIN on at least one project.");
        boolean isGlobalAdmin = isGlobalAdmin(caller);

        List<AdminProjectRow> administered = new ArrayList<>();
        Set<String> administeredNames = new HashSet<>();
        for (ApiDtos.WorkspaceSummary ws : workspaceService.listWorkspaces()) {
            if (!canAdminProject(ws, isGlobalAdmin)) continue;
            List<SecurityRepository.MembershipRecord> members = securityRepo.listMemberships(ws.name());
            administeredNames.add(ws.name());
            administered.add(new AdminProjectRow(
                    ws.name(), ws.dialect().name(), ws.tableCount(), ws.dataSourceCount(),
                    ws.version(), ws.sample(), ws.myRole(), members.size(), members
            ));
        }

        List<SecurityRepository.TeamRecord> teams = securityRepo.listTeams();
        List<EnrichedUserRow> users = SecurityDtos.enrichUsers(
                securityRepo.listUsers(), teams, securityRepo.listAllMemberships());

        List<AuditStore.AuditEvent> auditEvents = isGlobalAdmin
                ? auditStore.listRecent(null, 150)
                : auditStore.listRecent(null, 300).stream()
                        .filter(ev -> ev.projectName() != null && administeredNames.contains(ev.projectName()))
                        .limit(100)
                        .toList();

        List<SecurityRepository.ApiTokenRecord> tokens = isGlobalAdmin
                ? securityRepo.listApiTokens(null)
                : securityRepo.listApiTokens(caller.userId());

        return new AdminOverviewResponse(
                isGlobalAdmin, workspaceService.storageMode(), workspaceService.storageEngineLabel(),
                administered, users, teams, auditEvents, tokens, SecurityDtos.buildRoleCapabilities()
        );
    }

    @GetMapping("/summary")
    public AdminSummaryResponse adminSummary() throws IOException {
        SdgPrincipal caller = requireAdminPortalCaller();
        boolean isGlobalAdmin = isGlobalAdmin(caller);
        List<ApiDtos.WorkspaceSummary> allAccessible = workspaceService.listWorkspaces();
        Set<String> administeredNames = new LinkedHashSet<>();
        for (ApiDtos.WorkspaceSummary ws : allAccessible) {
            if (canAdminProject(ws, isGlobalAdmin)) administeredNames.add(ws.name());
        }
        long teamCount = isGlobalAdmin ? securityRepo.countTeams() : 0L;
        long userCount = isGlobalAdmin ? securityRepo.countUsers() : 0L;
        long auditCount = auditStore.countEvents(isGlobalAdmin ? null : administeredNames);
        long activeTokens = (isGlobalAdmin
                ? securityRepo.listApiTokens(null)
                : securityRepo.listApiTokens(caller.userId()))
                .stream().filter(t -> t.revokedAt() == null).count();

        return new AdminSummaryResponse(
                isGlobalAdmin, workspaceService.storageMode(), workspaceService.storageEngineLabel(),
                props.metaDb().migrationMode(), administeredNames.size(), allAccessible.size(),
                teamCount, userCount, auditCount, activeTokens, SecurityDtos.buildRoleCapabilities()
        );
    }

    @GetMapping("/projects")
    public PageResponse<AdminProjectSummaryRow> adminProjectsPage(
            @RequestParam(name = "q", required = false, defaultValue = "") String q,
            @RequestParam(name = "dialect", required = false, defaultValue = "ALL") String dialect,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "10") int size
    ) throws IOException {
        SdgPrincipal caller = requireAdminPortalCaller();
        boolean isGlobalAdmin = isGlobalAdmin(caller);
        String query = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        String dialectFilter = dialect == null ? "ALL" : dialect.trim().toUpperCase(Locale.ROOT);

        List<AdminProjectSummaryRow> matching = new ArrayList<>();
        for (ApiDtos.WorkspaceSummary ws : workspaceService.listWorkspaces()) {
            if (!canAdminProject(ws, isGlobalAdmin)) continue;
            if (!query.isEmpty() && !ws.name().toLowerCase(Locale.ROOT).contains(query)) continue;
            if (!"ALL".equals(dialectFilter) && !ws.dialect().name().equalsIgnoreCase(dialectFilter)) continue;

            List<SecurityRepository.MembershipRecord> members = securityRepo.listMemberships(ws.name());
            int teamCnt = (int) members.stream()
                    .filter(m -> m.principalType() == SecurityRepository.PrincipalType.GROUP).count();
            matching.add(new AdminProjectSummaryRow(
                    ws.name(), ws.dialect().name(), ws.tableCount(), ws.dataSourceCount(),
                    ws.version(), ws.sample(), ws.myRole(), teamCnt, members.size() - teamCnt, members.size()
            ));
        }
        return PageResponse.sliceList(matching, page, size);
    }

    @GetMapping("/teams")
    public PageResponse<SecurityRepository.TeamSummaryRecord> adminTeamsPage(
            @RequestParam(name = "q", required = false, defaultValue = "") String q,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "10") int size
    ) {
        authz.requireAppAdmin();
        return securityRepo.listTeamsPage(q, page, size);
    }

    @GetMapping("/teams/{teamName}/members")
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

    @GetMapping("/users")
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
            List<AdminUserSummaryRow> summaries = SecurityDtos.enrichUsers(rawPage.items(), allTeams, allMemberships)
                    .stream().map(SecurityAdminController::toUserSummaryRow).toList();
            return new PageResponse<>(summaries, rawPage.page(), rawPage.size(), rawPage.totalElements(), rawPage.totalPages());
        }

        // ASSIGNED / UNASSIGNED filters require computing effective project count across DB teams + direct grants
        String query = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        List<AdminUserSummaryRow> filtered = SecurityDtos.enrichUsers(securityRepo.listUsers(), allTeams, allMemberships)
                .stream()
                .filter(u -> query.isEmpty()
                        || u.email().toLowerCase(Locale.ROOT).contains(query)
                        || u.displayName().toLowerCase(Locale.ROOT).contains(query))
                .filter(u -> {
                    boolean hasAccess = u.appAdmin() || !u.projectRoles().isEmpty();
                    return "ASSIGNED".equals(flt) ? hasAccess : !hasAccess;
                })
                .map(SecurityAdminController::toUserSummaryRow)
                .toList();
        return PageResponse.sliceList(filtered, page, size);
    }

    @GetMapping("/users/{userId}")
    public EnrichedUserRow adminUserDetail(@PathVariable String userId) {
        authz.requireAppAdmin();
        SecurityRepository.UserRecord u = securityRepo.findUserById(userId)
                .orElseThrow(() -> new NoSuchElementException("User not found: " + userId));
        return SecurityDtos.enrichUsers(List.of(u), securityRepo.listTeams(), securityRepo.listAllMemberships()).getFirst();
    }

    @GetMapping("/audit")
    public PageResponse<AuditStore.AuditEvent> adminAuditPage(
            @RequestParam(name = "q", required = false, defaultValue = "") String q,
            @RequestParam(name = "category", required = false, defaultValue = "ALL") String category,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "15") int size
    ) throws IOException {
        SdgPrincipal caller = requireAdminPortalCaller();
        Set<String> allowedProjects = null;
        if (!isGlobalAdmin(caller)) {
            allowedProjects = new LinkedHashSet<>();
            for (ApiDtos.WorkspaceSummary ws : workspaceService.listWorkspaces()) {
                if (canAdminProject(ws, false)) allowedProjects.add(ws.name());
            }
        }
        return auditStore.searchPage(allowedProjects, q, category, page, size);
    }

    @GetMapping("/tokens")
    public List<SecurityRepository.ApiTokenRecord> adminTokens() {
        SdgPrincipal caller = requireAdminPortalCaller();
        return isGlobalAdmin(caller)
                ? securityRepo.listApiTokens(null)
                : securityRepo.listApiTokens(caller.userId());
    }

    @GetMapping(value = "/meta-ddl", produces = MediaType.TEXT_PLAIN_VALUE)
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

    @PutMapping("/users/{userId}/app-admin")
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

    private SdgPrincipal requireAdminPortalCaller() {
        return requireAdminPortalCaller("Access denied: Admin Portal requires APP_ADMIN or PROJECT_ADMIN.");
    }

    private SdgPrincipal requireAdminPortalCaller(String message) {
        SdgPrincipal caller = authz.currentPrincipal();
        if (!authz.canAccessAdminPortal(caller)) {
            throw new SecurityException(message);
        }
        return caller;
    }

    private boolean isGlobalAdmin(SdgPrincipal caller) {
        return props.auth().isNone() || caller.appAdmin();
    }

    private static boolean canAdminProject(ApiDtos.WorkspaceSummary ws, boolean isGlobalAdmin) {
        return isGlobalAdmin
                || (ws.myPermissions() != null && ws.myPermissions().contains(Permission.MEMBERSHIP_MANAGE.name()));
    }

    private static AdminUserSummaryRow toUserSummaryRow(EnrichedUserRow u) {
        return new AdminUserSummaryRow(
                u.userId(), u.issuer(), u.email(), u.displayName(), u.appAdmin(), u.lastLoginAt(),
                u.teams().size(), u.appAdmin() ? -1 : u.projectRoles().size()
        );
    }
}
