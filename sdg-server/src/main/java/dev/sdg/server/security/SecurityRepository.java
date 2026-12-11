package dev.sdg.server.security;

import dev.sdg.server.storage.PageResponse;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Persistence port for JIT-provisioned users ({@code sdg_users}), DB-managed internal teams
 * ({@code sdg_teams} / {@code sdg_team_members}), user/group project RBAC memberships
 * ({@code sdg_project_memberships}), and SHA-256 hashed scoped API tokens ({@code sdg_api_tokens}).
 */
public interface SecurityRepository {

    enum PrincipalType {
        USER,
        GROUP
    }

    record UserRecord(
            String userId,
            String issuer,
            String subject,
            String email,
            String displayName,
            boolean appAdmin,
            Instant createdAt,
            Instant lastLoginAt
    ) {}

    record TeamRecord(
            String teamName,
            String description,
            String createdBy,
            Instant createdAt,
            List<String> members
    ) {}

    record TeamSummaryRecord(
            String teamName,
            String description,
            String createdBy,
            Instant createdAt,
            long memberCount,
            long projectCount
    ) {}

    record MembershipRecord(
            String membershipId,
            String projectName,
            PrincipalType principalType,
            String principalId,
            ProjectRole role,
            String grantedBy,
            Instant grantedAt
    ) {}

    record ApiTokenRecord(
            String tokenId,
            String tokenName,
            String ownerUserId,
            String projectScope,
            ProjectRole role,
            Instant expiresAt,
            Instant revokedAt,
            Instant createdAt
    ) {
        public boolean isActive(Instant now) {
            if (revokedAt != null) return false;
            return expiresAt == null || expiresAt.isAfter(now);
        }
    }

    record CreatedApiToken(
            ApiTokenRecord token,
            String plaintextSecret
    ) {}

    UserRecord upsertUserOnLogin(String issuer, String subject, String email, String displayName, boolean appAdmin);

    List<UserRecord> listUsers();

    Optional<UserRecord> findUserById(String userId);

    long countUsers();

    PageResponse<UserRecord> listUsersPage(String query, Boolean appAdminOnly, int page, int size);

    UserRecord setUserAppAdmin(String userId, boolean appAdmin);

    // ---- DB-Managed Internal Teams (works even when Entra ID / OIDC emits zero group claims) ----

    List<TeamRecord> listTeams();

    long countTeams();

    PageResponse<TeamSummaryRecord> listTeamsPage(String query, int page, int size);

    PageResponse<String> listTeamMembersPage(String teamName, String query, int page, int size);

    Optional<TeamRecord> findTeam(String teamName);

    TeamRecord createTeam(String teamName, String description, String createdBy);

    void deleteTeam(String teamName);

    TeamRecord addTeamMember(String teamName, String userEmail, String addedBy);

    TeamRecord removeTeamMember(String teamName, String userEmail);

    Set<String> findTeamsForEmail(String email);

    /** Seeds starter teams matching the bundled sample RBAC grants when {@code sdg_teams} is empty. */
    void ensureDefaultTeams();

    // ---- Project RBAC Memberships ----

    List<MembershipRecord> listMemberships(String projectName);

    List<MembershipRecord> listAllMemberships();

    long countProjectAdmins(String projectName);

    Set<String> listAdministeredProjects(SdgPrincipal principal);

    MembershipRecord upsertMembership(
            String projectName,
            PrincipalType principalType,
            String principalId,
            ProjectRole role,
            String grantedBy
    );

    void deleteMembership(String projectName, String membershipId);

    Optional<ProjectRole> resolveEffectiveRole(SdgPrincipal principal, String projectName);

    Set<String> listMemberProjects(SdgPrincipal principal);

    /** Seeds default group memberships on bundled samples when a project has no memberships yet. */
    void ensureDefaultGroupMemberships(String projectName);

    // ---- Scoped CI/CD API Tokens ----

    CreatedApiToken createApiToken(
            String tokenName,
            String ownerUserId,
            String projectScope,
            ProjectRole role,
            Instant expiresAt
    );

    Optional<ApiTokenRecord> authenticateApiToken(String rawToken);

    List<ApiTokenRecord> listApiTokens(String ownerUserIdOrNullForAll);

    void revokeApiToken(String tokenId);
}
