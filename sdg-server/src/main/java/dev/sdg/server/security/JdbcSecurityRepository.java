package dev.sdg.server.security;

import dev.sdg.server.storage.PageResponse;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

/**
 * ANSI-portable JDBC implementation of {@link SecurityRepository} backed by {@code sdg_users},
 * {@code sdg_teams}, {@code sdg_team_members}, {@code sdg_project_memberships}, and {@code sdg_api_tokens}.
 *
 * <p>Delegates internal team persistence to {@link JdbcTeamRepository} and project RBAC memberships
 * and scoped API token operations to {@link JdbcMembershipAndTokenRepository}.
 */
public class JdbcSecurityRepository implements SecurityRepository {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final boolean useAnsiFetch;
    private final JdbcTeamRepository teamRepo;
    private final JdbcMembershipAndTokenRepository membershipAndTokenRepo;

    public JdbcSecurityRepository(JdbcClient jdbc, TransactionTemplate tx) {
        this(jdbc, tx, false);
    }

    public JdbcSecurityRepository(JdbcClient jdbc, TransactionTemplate tx, boolean useAnsiFetch) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.useAnsiFetch = useAnsiFetch;
        this.teamRepo = new JdbcTeamRepository(jdbc, tx, useAnsiFetch);
        this.membershipAndTokenRepo = new JdbcMembershipAndTokenRepository(jdbc, tx, this.teamRepo);
    }

    // ---- Users (sdg_users) ----

    @Override
    public UserRecord upsertUserOnLogin(
            String issuer, String subject, String email, String displayName, boolean appAdmin
    ) {
        long now = Instant.now().toEpochMilli();
        String safeIssuer = truncate(issuer != null ? issuer : "local", 255);
        String safeSubject = truncate(subject != null ? subject : email, 255);
        String safeEmail = truncate(email != null ? email.toLowerCase(Locale.ROOT) : safeSubject, 255);
        String safeName = truncate(displayName != null && !displayName.isBlank() ? displayName : safeEmail, 255);

        return tx.execute(_ -> {
            // 1. Exact (issuer, subject) lookup
            Optional<UserRecord> existing = jdbc.sql("""
                    SELECT user_id, issuer, subject, email, display_name, app_admin, created_at, last_login_at
                    FROM sdg_users
                    WHERE issuer = :issuer AND subject = :subject
                    """)
                    .param("issuer", safeIssuer)
                    .param("subject", safeSubject)
                    .query((rs, _) -> mapUser(rs))
                    .optional();

            // 2. Reconcile by (issuer, email) using idx_sdg_users_iss_email (email normalized lowercase on write)
            if (existing.isEmpty() && safeEmail != null && !safeEmail.isBlank()) {
                existing = jdbc.sql("""
                        SELECT user_id, issuer, subject, email, display_name, app_admin, created_at, last_login_at
                        FROM sdg_users
                        WHERE issuer = :issuer AND email = :email
                        ORDER BY created_at ASC
                        """)
                        .param("issuer", safeIssuer)
                        .param("email", safeEmail.toLowerCase(Locale.ROOT))
                        .query((rs, _) -> mapUser(rs))
                        .list()
                        .stream()
                        .findFirst();
            }

            if (existing.isPresent()) {
                UserRecord u = existing.get();
                boolean effectiveAdmin = u.appAdmin() || appAdmin;
                jdbc.sql("""
                        UPDATE sdg_users
                        SET subject = :subject, email = :email, display_name = :displayName,
                            app_admin = :appAdmin, last_login_at = :now
                        WHERE user_id = :userId
                        """)
                        .param("subject", safeSubject)
                        .param("email", safeEmail)
                        .param("displayName", safeName)
                        .param("appAdmin", effectiveAdmin)
                        .param("now", now)
                        .param("userId", u.userId())
                        .update();
                return new UserRecord(u.userId(), safeIssuer, safeSubject, safeEmail, safeName,
                        effectiveAdmin, u.createdAt(), Instant.ofEpochMilli(now));
            }

            String userId = UUID.randomUUID().toString();
            jdbc.sql("""
                    INSERT INTO sdg_users
                      (user_id, issuer, subject, email, display_name, app_admin, created_at, last_login_at)
                    VALUES
                      (:userId, :issuer, :subject, :email, :displayName, :appAdmin, :now, :now)
                    """)
                    .param("userId", userId)
                    .param("issuer", safeIssuer)
                    .param("subject", safeSubject)
                    .param("email", safeEmail)
                    .param("displayName", safeName)
                    .param("appAdmin", appAdmin)
                    .param("now", now)
                    .update();

            Instant ts = Instant.ofEpochMilli(now);
            return new UserRecord(userId, safeIssuer, safeSubject, safeEmail, safeName, appAdmin, ts, ts);
        });
    }

    @Override
    public List<UserRecord> listUsers() {
        return jdbc.sql("""
                SELECT user_id, issuer, subject, email, display_name, app_admin, created_at, last_login_at
                FROM sdg_users
                ORDER BY email ASC, last_login_at DESC
                """)
                .query((rs, _) -> mapUser(rs))
                .list();
    }

    @Override
    public Optional<UserRecord> findUserById(String userId) {
        return jdbc.sql("""
                SELECT user_id, issuer, subject, email, display_name, app_admin, created_at, last_login_at
                FROM sdg_users
                WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query((rs, _) -> mapUser(rs))
                .optional();
    }

    @Override
    public long countUsers() {
        Long cnt = jdbc.sql("SELECT COUNT(*) FROM sdg_users").query(Long.class).single();
        return cnt != null ? cnt : 0L;
    }

    @Override
    public PageResponse<UserRecord> listUsersPage(String query, Boolean appAdminOnly, int page, int size) {
        int safeSize = Math.max(1, Math.min(size, 100));
        int safePage = Math.max(0, page);
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        Map<String, Object> params = new LinkedHashMap<>();

        if (query != null && !query.isBlank()) {
            where.append(" AND (LOWER(email) LIKE :q OR LOWER(display_name) LIKE :q)");
            params.put("q", "%" + query.trim().toLowerCase(Locale.ROOT) + "%");
        }
        if (Boolean.TRUE.equals(appAdminOnly)) {
            where.append(" AND app_admin = :appAdmin");
            params.put("appAdmin", true);
        }

        JdbcClient.StatementSpec countSpec = jdbc.sql("SELECT COUNT(*) FROM sdg_users" + where);
        for (var e : params.entrySet()) countSpec = countSpec.param(e.getKey(), e.getValue());
        Long totalObj = countSpec.query(Long.class).single();
        long total = totalObj != null ? totalObj : 0L;
        if (total == 0) return PageResponse.of(List.of(), 0, safeSize, 0);

        int totalPages = (int) Math.ceil((double) total / safeSize);
        int clampedPage = Math.min(safePage, Math.max(0, totalPages - 1));
        int offset = clampedPage * safeSize;

        String sql = "SELECT user_id, issuer, subject, email, display_name, app_admin, created_at, last_login_at"
                + " FROM sdg_users" + where + " ORDER BY email ASC, last_login_at DESC"
                + PageResponse.sqlLimitOffsetClause(useAnsiFetch);
        JdbcClient.StatementSpec dataSpec = jdbc.sql(sql);
        for (var e : params.entrySet()) dataSpec = dataSpec.param(e.getKey(), e.getValue());
        dataSpec = dataSpec.param("limit", safeSize).param("offset", offset);

        List<UserRecord> items = dataSpec.query((rs, _) -> mapUser(rs)).list();
        return PageResponse.of(items, clampedPage, safeSize, total);
    }

    @Override
    public UserRecord setUserAppAdmin(String userId, boolean appAdmin) {
        int updated = jdbc.sql("UPDATE sdg_users SET app_admin = :appAdmin WHERE user_id = :userId")
                .param("appAdmin", appAdmin)
                .param("userId", userId)
                .update();
        if (updated == 0) {
            throw new NoSuchElementException("User not found: " + userId);
        }
        return jdbc.sql("""
                SELECT user_id, issuer, subject, email, display_name, app_admin, created_at, last_login_at
                FROM sdg_users WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query((rs, _) -> mapUser(rs))
                .single();
    }

    // ---- DB-Managed Internal Teams (delegated) ----

    @Override
    public List<TeamRecord> listTeams() { return teamRepo.listTeams(); }

    @Override
    public long countTeams() { return teamRepo.countTeams(); }

    @Override
    public Optional<TeamRecord> findTeam(String teamName) { return teamRepo.findTeam(teamName); }

    @Override
    public PageResponse<TeamSummaryRecord> listTeamsPage(String query, int page, int size) {
        return teamRepo.listTeamsPage(query, page, size);
    }

    @Override
    public PageResponse<String> listTeamMembersPage(String teamName, String query, int page, int size) {
        return teamRepo.listTeamMembersPage(teamName, query, page, size);
    }

    @Override
    public TeamRecord createTeam(String teamName, String description, String createdBy) {
        return teamRepo.createTeam(teamName, description, createdBy);
    }

    @Override
    public void deleteTeam(String teamName) { teamRepo.deleteTeam(teamName); }

    @Override
    public TeamRecord addTeamMember(String teamName, String userEmail, String addedBy) {
        return teamRepo.addTeamMember(teamName, userEmail, addedBy);
    }

    @Override
    public TeamRecord removeTeamMember(String teamName, String userEmail) {
        return teamRepo.removeTeamMember(teamName, userEmail);
    }

    @Override
    public Set<String> findTeamsForEmail(String email) { return teamRepo.findTeamsForEmail(email); }

    @Override
    public void ensureDefaultTeams() { teamRepo.ensureDefaultTeams(); }

    // ---- Project RBAC Memberships & Scoped API Tokens (delegated) ----

    @Override
    public List<MembershipRecord> listMemberships(String projectName) {
        return membershipAndTokenRepo.listMemberships(projectName);
    }

    @Override
    public List<MembershipRecord> listAllMemberships() {
        return membershipAndTokenRepo.listAllMemberships();
    }

    @Override
    public long countProjectAdmins(String projectName) {
        return membershipAndTokenRepo.countProjectAdmins(projectName);
    }

    @Override
    public Set<String> listAdministeredProjects(SdgPrincipal principal) {
        return membershipAndTokenRepo.listAdministeredProjects(principal);
    }

    @Override
    public MembershipRecord upsertMembership(
            String projectName,
            PrincipalType principalType,
            String principalId,
            ProjectRole role,
            String grantedBy
    ) {
        return membershipAndTokenRepo.upsertMembership(projectName, principalType, principalId, role, grantedBy);
    }

    @Override
    public void deleteMembership(String projectName, String membershipId) {
        membershipAndTokenRepo.deleteMembership(projectName, membershipId);
    }

    @Override
    public Optional<ProjectRole> resolveEffectiveRole(SdgPrincipal principal, String projectName) {
        return membershipAndTokenRepo.resolveEffectiveRole(principal, projectName);
    }

    @Override
    public Set<String> listMemberProjects(SdgPrincipal principal) {
        return membershipAndTokenRepo.listMemberProjects(principal);
    }

    @Override
    public void ensureDefaultGroupMemberships(String projectName) {
        membershipAndTokenRepo.ensureDefaultGroupMemberships(projectName);
    }

    @Override
    public CreatedApiToken createApiToken(
            String tokenName,
            String ownerUserId,
            String projectScope,
            ProjectRole role,
            Instant expiresAt
    ) {
        return membershipAndTokenRepo.createApiToken(tokenName, ownerUserId, projectScope, role, expiresAt);
    }

    @Override
    public Optional<ApiTokenRecord> authenticateApiToken(String rawToken) {
        return membershipAndTokenRepo.authenticateApiToken(rawToken);
    }

    @Override
    public List<ApiTokenRecord> listApiTokens(String ownerUserIdOrNullForAll) {
        return membershipAndTokenRepo.listApiTokens(ownerUserIdOrNullForAll);
    }

    @Override
    public void revokeApiToken(String tokenId) {
        membershipAndTokenRepo.revokeApiToken(tokenId);
    }

    // ---- Shared Principal Normalization & Matching Helpers ----

    static Optional<ProjectRole> matchHighestRole(
            SdgPrincipal principal, Set<String> effectiveGroups, Collection<MembershipRecord> memberships
    ) {
        ProjectRole best = null;
        for (MembershipRecord m : memberships) {
            if (matchesPrincipal(principal, effectiveGroups, m)) {
                best = ProjectRole.higherOf(best, m.role());
            }
        }
        return Optional.ofNullable(best);
    }

    static boolean matchesPrincipal(SdgPrincipal principal, Set<String> effectiveGroups, MembershipRecord m) {
        if (m.principalType() == PrincipalType.USER) {
            String pid = m.principalId();
            if (pid == null) return false;
            return pid.equalsIgnoreCase(principal.email())
                    || pid.equalsIgnoreCase(principal.userId())
                    || pid.equalsIgnoreCase(principal.subject());
        }
        if (effectiveGroups.isEmpty() || m.principalId() == null) return false;
        String bare = m.principalId().startsWith("/") ? m.principalId().substring(1) : m.principalId();
        return effectiveGroups.contains(m.principalId().toLowerCase(Locale.ROOT))
                || effectiveGroups.contains(bare.toLowerCase(Locale.ROOT));
    }

    static String normalizePrincipalId(PrincipalType type, String principalId) {
        if (principalId == null || principalId.isBlank()) {
            throw new IllegalArgumentException("Principal identifier is required");
        }
        String trimmed = principalId.trim();
        if (type == PrincipalType.GROUP && trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        return type == PrincipalType.USER ? trimmed.toLowerCase(Locale.ROOT) : trimmed.toLowerCase(Locale.ROOT);
    }

    static String normalizeTeamName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Team name is required");
        }
        String cleaned = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "-");
        if (cleaned.isBlank()) {
            throw new IllegalArgumentException("Invalid team name: " + raw);
        }
        return truncate(cleaned, 128);
    }

    static String normalizeEmail(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("User email is required");
        }
        return truncate(raw.trim().toLowerCase(Locale.ROOT), 255);
    }

    static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static UserRecord mapUser(ResultSet rs) throws SQLException {
        long lastLogin = rs.getLong("last_login_at");
        Instant lastLoginAt = rs.wasNull() ? null : Instant.ofEpochMilli(lastLogin);
        return new UserRecord(
                rs.getString("user_id"),
                rs.getString("issuer"),
                rs.getString("subject"),
                rs.getString("email"),
                rs.getString("display_name"),
                rs.getBoolean("app_admin"),
                Instant.ofEpochMilli(rs.getLong("created_at")),
                lastLoginAt
        );
    }
}
