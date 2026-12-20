package dev.sdg.server.security;

import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.SecurityDtos.CreateTeamRequest;
import dev.sdg.server.security.SecurityDtos.TeamMemberRequest;
import dev.sdg.server.security.SecurityDtos.UpsertMembershipRequest;
import dev.sdg.server.storage.AuditStore;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * REST endpoints for project RBAC memberships (User &amp; Group principals), internal SDG teams,
 * user directory autocomplete, and configured secret-provider status.
 *
 * <p>Authentication/session/API-token endpoints live in {@link AuthSessionController};
 * Admin Portal endpoints live in {@link SecurityAdminController}.
 */
@RestController
@RequestMapping("/api")
public class SecurityController {

    private final SdgProperties props;
    private final SecurityRepository securityRepo;
    private final AuthorizationService authz;
    private final AuditStore auditStore;
    private final ServerSecretService secretService;

    public SecurityController(
            SdgProperties props,
            SecurityRepository securityRepo,
            AuthorizationService authz,
            AuditStore auditStore,
            ServerSecretService secretService
    ) {
        this.props = props;
        this.securityRepo = securityRepo;
        this.authz = authz;
        this.auditStore = auditStore;
        this.secretService = secretService;
    }

    @GetMapping("/v1/secrets/providers")
    public ServerSecretService.SecretProvidersResponse secretProviders() {
        return secretService.describeProviders();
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

    // ---- Project RBAC Memberships ----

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
                "roleCapabilities", SecurityDtos.buildRoleCapabilities()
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
}
