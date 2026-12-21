package dev.sdg.server.security;

import dev.sdg.server.security.SecurityRepository.ApiTokenRecord;
import dev.sdg.server.security.SecurityRepository.CreatedApiToken;
import dev.sdg.server.security.SecurityRepository.MembershipRecord;
import dev.sdg.server.security.SecurityRepository.PrincipalType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

import static dev.sdg.server.security.JdbcSecurityRepository.matchHighestRole;
import static dev.sdg.server.security.JdbcSecurityRepository.normalizePrincipalId;
import static dev.sdg.server.security.JdbcSecurityRepository.truncate;

/**
 * Package-private JDBC delegate for project RBAC memberships ({@code sdg_project_memberships}),
 * bundled sample group membership seeding, and SHA-256 hashed scoped API tokens ({@code sdg_api_tokens}).
 */
final class JdbcMembershipAndTokenRepository {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final JdbcTeamRepository teamRepo;

    JdbcMembershipAndTokenRepository(JdbcClient jdbc, TransactionTemplate tx, JdbcTeamRepository teamRepo) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.teamRepo = teamRepo;
    }

    // ---- Project RBAC Memberships ----

    List<MembershipRecord> listMemberships(String projectName) {
        return jdbc.sql("""
                SELECT membership_id, project_name, principal_type, principal_id, role_name, granted_by, granted_at
                FROM sdg_project_memberships
                WHERE project_name = :project
                ORDER BY principal_type ASC, principal_id ASC
                """)
                .param("project", projectName)
                .query((rs, _) -> mapMembership(rs))
                .list();
    }

    List<MembershipRecord> listAllMemberships() {
        return jdbc.sql("""
                SELECT membership_id, project_name, principal_type, principal_id, role_name, granted_by, granted_at
                FROM sdg_project_memberships
                ORDER BY project_name ASC, principal_type ASC, principal_id ASC
                """)
                .query((rs, _) -> mapMembership(rs))
                .list();
    }

    long countProjectAdmins(String projectName) {
        Long cnt = jdbc.sql("""
                SELECT COUNT(*) FROM sdg_project_memberships
                WHERE project_name = :project AND role_name = 'PROJECT_ADMIN'
                """)
                .param("project", projectName)
                .query(Long.class)
                .single();
        return cnt != null ? cnt : 0L;
    }

    Set<String> listAdministeredProjects(SdgPrincipal principal) {
        return queryProjectsForPrincipal(principal, ProjectRole.PROJECT_ADMIN);
    }

    MembershipRecord upsertMembership(
            String projectName,
            PrincipalType principalType,
            String principalId,
            ProjectRole role,
            String grantedBy
    ) {
        String normPrincipal = normalizePrincipalId(principalType, principalId);
        long now = Instant.now().toEpochMilli();
        String safeGranter = truncate(grantedBy != null ? grantedBy : "system", 128);

        return tx.execute(_ -> {
            Optional<String> existingId = jdbc.sql("""
                    SELECT membership_id FROM sdg_project_memberships
                    WHERE project_name = :project AND principal_type = :pType AND principal_id = :pId
                    """)
                    .param("project", projectName)
                    .param("pType", principalType.name())
                    .param("pId", normPrincipal)
                    .query(String.class)
                    .optional();

            if (existingId.isPresent()) {
                jdbc.sql("""
                        UPDATE sdg_project_memberships
                        SET role_name = :role, granted_by = :grantedBy, granted_at = :now
                        WHERE membership_id = :id
                        """)
                        .param("role", role.name())
                        .param("grantedBy", safeGranter)
                        .param("now", now)
                        .param("id", existingId.get())
                        .update();
                return new MembershipRecord(existingId.get(), projectName, principalType, normPrincipal,
                        role, safeGranter, Instant.ofEpochMilli(now));
            }

            String id = UUID.randomUUID().toString();
            jdbc.sql("""
                    INSERT INTO sdg_project_memberships
                      (membership_id, project_name, principal_type, principal_id, role_name, granted_by, granted_at)
                    VALUES
                      (:id, :project, :pType, :pId, :role, :grantedBy, :now)
                    """)
                    .param("id", id)
                    .param("project", projectName)
                    .param("pType", principalType.name())
                    .param("pId", normPrincipal)
                    .param("role", role.name())
                    .param("grantedBy", safeGranter)
                    .param("now", now)
                    .update();
            return new MembershipRecord(id, projectName, principalType, normPrincipal,
                    role, safeGranter, Instant.ofEpochMilli(now));
        });
    }

    void deleteMembership(String projectName, String membershipId) {
        jdbc.sql("""
                DELETE FROM sdg_project_memberships
                WHERE project_name = :project AND membership_id = :id
                """)
                .param("project", projectName)
                .param("id", membershipId)
                .update();
    }

    Optional<ProjectRole> resolveEffectiveRole(SdgPrincipal principal, String projectName) {
        Set<String> effectiveGroups = resolveEffectiveGroups(principal);
        List<MembershipRecord> memberships = listMemberships(projectName);
        return matchHighestRole(principal, effectiveGroups, memberships);
    }

    Set<String> listMemberProjects(SdgPrincipal principal) {
        return queryProjectsForPrincipal(principal, null);
    }

    /**
     * SARGable SQL predicate pushdown backed by covering index {@code idx_sdg_memb_principal}.
     */
    private Set<String> queryProjectsForPrincipal(SdgPrincipal principal, ProjectRole requiredRoleOrNull) {
        Set<String> userIds = new LinkedHashSet<>();
        if (principal.email() != null && !principal.email().isBlank()) {
            userIds.add(principal.email().trim().toLowerCase(Locale.ROOT));
        }
        if (principal.userId() != null && !principal.userId().isBlank()) {
            userIds.add(principal.userId().trim().toLowerCase(Locale.ROOT));
        }
        if (principal.subject() != null && !principal.subject().isBlank()) {
            userIds.add(principal.subject().trim().toLowerCase(Locale.ROOT));
        }

        Set<String> groupIds = new LinkedHashSet<>();
        for (String g : resolveEffectiveGroups(principal)) {
            if (g != null && !g.isBlank()) {
                String clean = g.startsWith("/") ? g.substring(1) : g;
                groupIds.add(clean.toLowerCase(Locale.ROOT));
            }
        }

        if (userIds.isEmpty() && groupIds.isEmpty()) {
            return Set.of();
        }

        List<String> branches = new ArrayList<>();
        Map<String, Object> params = new LinkedHashMap<>();
        int idx = 0;

        if (!userIds.isEmpty()) {
            List<String> ph = new ArrayList<>();
            for (String u : userIds) {
                String k = "u" + (idx++);
                ph.add(":" + k);
                params.put(k, u);
            }
            branches.add("(principal_type = 'USER' AND principal_id IN (" + String.join(", ", ph) + "))");
        }
        if (!groupIds.isEmpty()) {
            List<String> ph = new ArrayList<>();
            for (String g : groupIds) {
                String k = "g" + (idx++);
                ph.add(":" + k);
                params.put(k, g);
            }
            branches.add("(principal_type = 'GROUP' AND principal_id IN (" + String.join(", ", ph) + "))");
        }

        StringBuilder sql = new StringBuilder(
                "SELECT DISTINCT project_name FROM sdg_project_memberships WHERE ("
                        + String.join(" OR ", branches) + ")"
        );
        if (requiredRoleOrNull != null) {
            sql.append(" AND role_name = :roleName");
            params.put("roleName", requiredRoleOrNull.name());
        }
        sql.append(" ORDER BY project_name ASC");

        JdbcClient.StatementSpec spec = jdbc.sql(sql.toString());
        for (var e : params.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        return new LinkedHashSet<>(spec.query(String.class).list());
    }

    void ensureDefaultGroupMemberships(String projectName) {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM sdg_project_memberships WHERE project_name = :project")
                .param("project", projectName)
                .query(Integer.class)
                .single();
        if (count != null && count > 0) return;

        switch (projectName) {
            case "live-pg-mysql-multi-db", "enterprise-invariants" -> {
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-project-leads", ProjectRole.PROJECT_ADMIN, "system");
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-editors", ProjectRole.EDITOR, "system");
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-qa-runners", ProjectRole.RUNNER, "system");
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-auditors", ProjectRole.VIEWER, "system");
            }
            case "ecommerce-postgres" -> {
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-project-leads", ProjectRole.PROJECT_ADMIN, "system");
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-editors", ProjectRole.EDITOR, "system");
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-qa-runners", ProjectRole.RUNNER, "system");
            }
            case "banking-db2-zos" -> {
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-auditors", ProjectRole.VIEWER, "system");
            }
            case "orders-sqlserver" -> {
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-project-leads", ProjectRole.EDITOR, "system");
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-editors", ProjectRole.EDITOR, "system");
            }
            case "enterprise-multi-db" -> {
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-qa-runners", ProjectRole.RUNNER, "system");
            }
            default -> {
                upsertMembership(projectName, PrincipalType.GROUP, "sdg-project-leads", ProjectRole.PROJECT_ADMIN, "system");
            }
        }
    }

    // ---- Scoped CI/CD API Tokens ----

    CreatedApiToken createApiToken(
            String tokenName,
            String ownerUserId,
            String projectScope,
            ProjectRole role,
            Instant expiresAt
    ) {
        String id = UUID.randomUUID().toString();
        String plaintext = ApiTokenGenerator.generatePlaintextToken();
        String hash = ApiTokenGenerator.hashToken(plaintext);
        long now = Instant.now().toEpochMilli();
        Long expMs = expiresAt != null ? expiresAt.toEpochMilli() : null;
        String scope = (projectScope != null && !projectScope.isBlank()) ? projectScope.trim() : null;

        jdbc.sql("""
                INSERT INTO sdg_api_tokens
                  (token_id, token_name, token_hash, owner_user_id, project_scope, role_name, expires_at, revoked_at, created_at)
                VALUES
                  (:id, :name, :hash, :owner, :scope, :role, :expiresAt, NULL, :createdAt)
                """)
                .param("id", id)
                .param("name", truncate(tokenName, 128))
                .param("hash", hash)
                .param("owner", truncate(ownerUserId, 36))
                .param("scope", truncate(scope, 128))
                .param("role", role.name())
                .param("expiresAt", expMs)
                .param("createdAt", now)
                .update();

        ApiTokenRecord rec = new ApiTokenRecord(
                id, truncate(tokenName, 128), truncate(ownerUserId, 36), scope, role,
                expiresAt, null, Instant.ofEpochMilli(now)
        );
        return new CreatedApiToken(rec, plaintext);
    }

    Optional<ApiTokenRecord> authenticateApiToken(String rawToken) {
        if (rawToken == null || !rawToken.startsWith(ApiTokenGenerator.PREFIX)) {
            return Optional.empty();
        }
        String candidateHash = ApiTokenGenerator.hashToken(rawToken);
        record RowWithHash(ApiTokenRecord rec, String storedHash) {}

        Optional<RowWithHash> found = jdbc.sql("""
                SELECT token_id, token_name, token_hash, owner_user_id, project_scope, role_name,
                       expires_at, revoked_at, created_at
                FROM sdg_api_tokens
                WHERE token_hash = :hash
                """)
                .param("hash", candidateHash)
                .query((rs, _) -> new RowWithHash(mapToken(rs), rs.getString("token_hash")))
                .optional();

        if (found.isEmpty()) return Optional.empty();
        RowWithHash row = found.get();
        if (!ApiTokenGenerator.constantTimeHashEquals(row.storedHash(), candidateHash)) {
            return Optional.empty();
        }
        if (!row.rec().isActive(Instant.now())) {
            return Optional.empty();
        }
        return Optional.of(row.rec());
    }

    List<ApiTokenRecord> listApiTokens(String ownerUserIdOrNullForAll) {
        if (ownerUserIdOrNullForAll != null && !ownerUserIdOrNullForAll.isBlank()) {
            return jdbc.sql("""
                    SELECT token_id, token_name, owner_user_id, project_scope, role_name,
                           expires_at, revoked_at, created_at
                    FROM sdg_api_tokens
                    WHERE owner_user_id = :owner
                    ORDER BY created_at DESC
                    """)
                    .param("owner", ownerUserIdOrNullForAll)
                    .query((rs, _) -> mapToken(rs))
                    .list();
        }
        return jdbc.sql("""
                SELECT token_id, token_name, owner_user_id, project_scope, role_name,
                       expires_at, revoked_at, created_at
                FROM sdg_api_tokens
                ORDER BY created_at DESC
                """)
                .query((rs, _) -> mapToken(rs))
                .list();
    }

    void revokeApiToken(String tokenId) {
        jdbc.sql("UPDATE sdg_api_tokens SET revoked_at = :now WHERE token_id = :id")
                .param("now", Instant.now().toEpochMilli())
                .param("id", tokenId)
                .update();
    }

    /**
     * Effective groups = OIDC/IdP token groups (if any) UNION internal SDG DB teams ({@code sdg_team_members}).
     */
    private Set<String> resolveEffectiveGroups(SdgPrincipal principal) {
        Set<String> combined = new LinkedHashSet<>(principal.normalizedGroups());
        combined.addAll(teamRepo.findTeamsForEmail(principal.email()));
        return combined;
    }

    private static MembershipRecord mapMembership(ResultSet rs) throws SQLException {
        return new MembershipRecord(
                rs.getString("membership_id"),
                rs.getString("project_name"),
                PrincipalType.valueOf(rs.getString("principal_type")),
                rs.getString("principal_id"),
                ProjectRole.parse(rs.getString("role_name")),
                rs.getString("granted_by"),
                Instant.ofEpochMilli(rs.getLong("granted_at"))
        );
    }

    private static ApiTokenRecord mapToken(ResultSet rs) throws SQLException {
        long exp = rs.getLong("expires_at");
        Instant expiresAt = rs.wasNull() ? null : Instant.ofEpochMilli(exp);
        long rev = rs.getLong("revoked_at");
        Instant revokedAt = rs.wasNull() ? null : Instant.ofEpochMilli(rev);
        return new ApiTokenRecord(
                rs.getString("token_id"),
                rs.getString("token_name"),
                rs.getString("owner_user_id"),
                rs.getString("project_scope"),
                ProjectRole.parse(rs.getString("role_name")),
                expiresAt,
                revokedAt,
                Instant.ofEpochMilli(rs.getLong("created_at"))
        );
    }
}
