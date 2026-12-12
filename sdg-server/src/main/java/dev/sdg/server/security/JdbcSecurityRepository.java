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
 */
public class JdbcSecurityRepository implements SecurityRepository {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final boolean useAnsiFetch;

    public JdbcSecurityRepository(JdbcClient jdbc, TransactionTemplate tx) {
        this(jdbc, tx, false);
    }

    public JdbcSecurityRepository(JdbcClient jdbc, TransactionTemplate tx, boolean useAnsiFetch) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.useAnsiFetch = useAnsiFetch;
    }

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

    // ---- DB-Managed Internal Teams ----

    @Override
    public List<TeamRecord> listTeams() {
        record TeamRow(String teamName, String description, String createdBy, Instant createdAt) {}
        List<TeamRow> rows = jdbc.sql("""
                SELECT team_name, description, created_by, created_at
                FROM sdg_teams
                ORDER BY team_name ASC
                """)
                .query((rs, _) -> new TeamRow(
                        rs.getString("team_name"),
                        rs.getString("description"),
                        rs.getString("created_by"),
                        Instant.ofEpochMilli(rs.getLong("created_at"))
                ))
                .list();

        Map<String, List<String>> membersByTeam = new HashMap<>();
        jdbc.sql("SELECT team_name, user_email FROM sdg_team_members ORDER BY user_email ASC")
                .query((rs, _) -> Map.entry(rs.getString("team_name"), rs.getString("user_email")))
                .list()
                .forEach(e -> membersByTeam.computeIfAbsent(e.getKey(), _ -> new ArrayList<>()).add(e.getValue()));

        return rows.stream()
                .map(r -> new TeamRecord(
                        r.teamName(), r.description(), r.createdBy(), r.createdAt(),
                        List.copyOf(membersByTeam.getOrDefault(r.teamName(), List.of()))
                ))
                .toList();
    }

    @Override
    public long countTeams() {
        Long cnt = jdbc.sql("SELECT COUNT(*) FROM sdg_teams").query(Long.class).single();
        return cnt != null ? cnt : 0L;
    }

    @Override
    public Optional<TeamRecord> findTeam(String teamName) {
        String norm = normalizeTeamName(teamName);
        return jdbc.sql("""
                SELECT team_name, description, created_by, created_at
                FROM sdg_teams
                WHERE team_name = :name
                """)
                .param("name", norm)
                .query((rs, _) -> new TeamRecord(
                        rs.getString("team_name"),
                        rs.getString("description"),
                        rs.getString("created_by"),
                        Instant.ofEpochMilli(rs.getLong("created_at")),
                        jdbc.sql("SELECT user_email FROM sdg_team_members WHERE team_name = :team ORDER BY user_email ASC")
                                .param("team", norm)
                                .query(String.class)
                                .list()
                ))
                .optional();
    }

    @Override
    public PageResponse<TeamSummaryRecord> listTeamsPage(String query, int page, int size) {
        int safeSize = Math.max(1, Math.min(size, 100));
        int safePage = Math.max(0, page);
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        Map<String, Object> params = new LinkedHashMap<>();
        if (query != null && !query.isBlank()) {
            where.append(" AND (LOWER(t.team_name) LIKE :q OR LOWER(COALESCE(t.description, '')) LIKE :q)");
            params.put("q", "%" + query.trim().toLowerCase(Locale.ROOT) + "%");
        }

        JdbcClient.StatementSpec countSpec = jdbc.sql("SELECT COUNT(*) FROM sdg_teams t" + where);
        for (var e : params.entrySet()) countSpec = countSpec.param(e.getKey(), e.getValue());
        Long totalObj = countSpec.query(Long.class).single();
        long total = totalObj != null ? totalObj : 0L;
        if (total == 0) return PageResponse.of(List.of(), 0, safeSize, 0);

        int totalPages = (int) Math.ceil((double) total / safeSize);
        int clampedPage = Math.min(safePage, Math.max(0, totalPages - 1));
        int offset = clampedPage * safeSize;

        String sql = """
                SELECT t.team_name, t.description, t.created_by, t.created_at,
                       (SELECT COUNT(*) FROM sdg_team_members m WHERE m.team_name = t.team_name) AS member_cnt,
                       (SELECT COUNT(DISTINCT pm.project_name) FROM sdg_project_memberships pm
                         WHERE pm.principal_type = 'GROUP' AND pm.principal_id = t.team_name) AS proj_cnt
                FROM sdg_teams t
                """ + where + " ORDER BY t.team_name ASC" + PageResponse.sqlLimitOffsetClause(useAnsiFetch);

        JdbcClient.StatementSpec dataSpec = jdbc.sql(sql);
        for (var e : params.entrySet()) dataSpec = dataSpec.param(e.getKey(), e.getValue());
        dataSpec = dataSpec.param("limit", safeSize).param("offset", offset);

        List<TeamSummaryRecord> items = dataSpec.query((rs, _) -> new TeamSummaryRecord(
                rs.getString("team_name"),
                rs.getString("description"),
                rs.getString("created_by"),
                Instant.ofEpochMilli(rs.getLong("created_at")),
                rs.getLong("member_cnt"),
                rs.getLong("proj_cnt")
        )).list();
        return PageResponse.of(items, clampedPage, safeSize, total);
    }

    @Override
    public PageResponse<String> listTeamMembersPage(String teamName, String query, int page, int size) {
        String norm = normalizeTeamName(teamName);
        int safeSize = Math.max(1, Math.min(size, 100));
        int safePage = Math.max(0, page);
        StringBuilder where = new StringBuilder(" WHERE team_name = :team");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("team", norm);
        if (query != null && !query.isBlank()) {
            where.append(" AND LOWER(user_email) LIKE :q");
            params.put("q", "%" + query.trim().toLowerCase(Locale.ROOT) + "%");
        }

        JdbcClient.StatementSpec countSpec = jdbc.sql("SELECT COUNT(*) FROM sdg_team_members" + where);
        for (var e : params.entrySet()) countSpec = countSpec.param(e.getKey(), e.getValue());
        Long totalObj = countSpec.query(Long.class).single();
        long total = totalObj != null ? totalObj : 0L;
        if (total == 0) return PageResponse.of(List.of(), 0, safeSize, 0);

        int totalPages = (int) Math.ceil((double) total / safeSize);
        int clampedPage = Math.min(safePage, Math.max(0, totalPages - 1));
        int offset = clampedPage * safeSize;

        String sql = "SELECT user_email FROM sdg_team_members" + where
                + " ORDER BY user_email ASC" + PageResponse.sqlLimitOffsetClause(useAnsiFetch);
        JdbcClient.StatementSpec dataSpec = jdbc.sql(sql);
        for (var e : params.entrySet()) dataSpec = dataSpec.param(e.getKey(), e.getValue());
        dataSpec = dataSpec.param("limit", safeSize).param("offset", offset);

        List<String> items = dataSpec.query(String.class).list();
        return PageResponse.of(items, clampedPage, safeSize, total);
    }

    @Override
    public TeamRecord createTeam(String teamName, String description, String createdBy) {
        String norm = normalizeTeamName(teamName);
        String desc = truncate(description != null ? description.trim() : "", 512);
        String creator = truncate(createdBy != null ? createdBy : "system", 128);
        long now = Instant.now().toEpochMilli();

        return tx.execute(_ -> {
            Integer exists = jdbc.sql("SELECT COUNT(*) FROM sdg_teams WHERE team_name = :name")
                    .param("name", norm)
                    .query(Integer.class)
                    .single();
            if (exists != null && exists > 0) {
                throw new IllegalArgumentException("Team '" + norm + "' already exists");
            }
            jdbc.sql("""
                    INSERT INTO sdg_teams (team_name, description, created_by, created_at)
                    VALUES (:name, :desc, :createdBy, :now)
                    """)
                    .param("name", norm)
                    .param("desc", desc)
                    .param("createdBy", creator)
                    .param("now", now)
                    .update();
            return new TeamRecord(norm, desc, creator, Instant.ofEpochMilli(now), List.of());
        });
    }

    @Override
    public void deleteTeam(String teamName) {
        String norm = normalizeTeamName(teamName);
        tx.executeWithoutResult(_ -> {
            jdbc.sql("""
                    DELETE FROM sdg_project_memberships
                    WHERE principal_type = 'GROUP' AND principal_id = :name
                    """)
                    .param("name", norm)
                    .update();
            jdbc.sql("DELETE FROM sdg_team_members WHERE team_name = :name")
                    .param("name", norm)
                    .update();
            jdbc.sql("DELETE FROM sdg_teams WHERE team_name = :name")
                    .param("name", norm)
                    .update();
        });
    }

    @Override
    public TeamRecord addTeamMember(String teamName, String userEmail, String addedBy) {
        String normTeam = normalizeTeamName(teamName);
        String normEmail = normalizeEmail(userEmail);
        String actor = truncate(addedBy != null ? addedBy : "system", 128);
        long now = Instant.now().toEpochMilli();

        return tx.execute(_ -> {
            Integer teamExists = jdbc.sql("SELECT COUNT(*) FROM sdg_teams WHERE team_name = :name")
                    .param("name", normTeam)
                    .query(Integer.class)
                    .single();
            if (teamExists == null || teamExists == 0) {
                throw new NoSuchElementException("Team not found: " + normTeam);
            }
            Integer memberExists = jdbc.sql("""
                    SELECT COUNT(*) FROM sdg_team_members
                    WHERE team_name = :team AND LOWER(user_email) = :email
                    """)
                    .param("team", normTeam)
                    .param("email", normEmail)
                    .query(Integer.class)
                    .single();
            if (memberExists == null || memberExists == 0) {
                jdbc.sql("""
                        INSERT INTO sdg_team_members (team_name, user_email, added_by, added_at)
                        VALUES (:team, :email, :addedBy, :now)
                        """)
                        .param("team", normTeam)
                        .param("email", normEmail)
                        .param("addedBy", actor)
                        .param("now", now)
                        .update();
            }
            return loadSingleTeam(normTeam);
        });
    }

    @Override
    public TeamRecord removeTeamMember(String teamName, String userEmail) {
        String normTeam = normalizeTeamName(teamName);
        String normEmail = normalizeEmail(userEmail);
        return tx.execute(_ -> {
            jdbc.sql("""
                    DELETE FROM sdg_team_members
                    WHERE team_name = :team AND LOWER(user_email) = :email
                    """)
                    .param("team", normTeam)
                    .param("email", normEmail)
                    .update();
            return loadSingleTeam(normTeam);
        });
    }

    @Override
    public Set<String> findTeamsForEmail(String email) {
        if (email == null || email.isBlank()) return Set.of();
        List<String> teams = jdbc.sql("""
                SELECT team_name FROM sdg_team_members
                WHERE user_email = :email
                """)
                .param("email", email.trim().toLowerCase(Locale.ROOT))
                .query(String.class)
                .list();
        Set<String> out = new LinkedHashSet<>();
        for (String t : teams) {
            if (t != null && !t.isBlank()) out.add(t.trim().toLowerCase(Locale.ROOT));
        }
        return out;
    }

    @Override
    public void ensureDefaultTeams() {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM sdg_teams")
                .query(Integer.class)
                .single();
        if (count != null && count > 0) return;

        seedTeamWithMember("sdg-project-leads", "Project leads with PROJECT_ADMIN ownership on assigned projects", "lead@sdg.local");
        seedTeamWithMember("sdg-editors", "Data engineers editing schema rules, templates, and PII policies", "dev@sdg.local");
        seedTeamWithMember("sdg-qa-runners", "QA engineers running Generate & Copy/Mask pipelines (PII locked)", "qa@sdg.local");
        seedTeamWithMember("sdg-auditors", "Read-only compliance & security auditors", "auditor@sdg.local");
    }

    private void seedTeamWithMember(String teamName, String desc, String email) {
        createTeam(teamName, desc, "system");
        addTeamMember(teamName, email, "system");
    }

    private TeamRecord loadSingleTeam(String normTeam) {
        return listTeams().stream()
                .filter(t -> t.teamName().equalsIgnoreCase(normTeam))
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("Team not found: " + normTeam));
    }

    // ---- Project RBAC Memberships ----

    @Override
    public List<MembershipRecord> listMemberships(String projectName) {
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

    @Override
    public List<MembershipRecord> listAllMemberships() {
        return jdbc.sql("""
                SELECT membership_id, project_name, principal_type, principal_id, role_name, granted_by, granted_at
                FROM sdg_project_memberships
                ORDER BY project_name ASC, principal_type ASC, principal_id ASC
                """)
                .query((rs, _) -> mapMembership(rs))
                .list();
    }

    @Override
    public long countProjectAdmins(String projectName) {
        Long cnt = jdbc.sql("""
                SELECT COUNT(*) FROM sdg_project_memberships
                WHERE project_name = :project AND role_name = 'PROJECT_ADMIN'
                """)
                .param("project", projectName)
                .query(Long.class)
                .single();
        return cnt != null ? cnt : 0L;
    }

    @Override
    public Set<String> listAdministeredProjects(SdgPrincipal principal) {
        return queryProjectsForPrincipal(principal, ProjectRole.PROJECT_ADMIN);
    }

    @Override
    public MembershipRecord upsertMembership(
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

    @Override
    public void deleteMembership(String projectName, String membershipId) {
        jdbc.sql("""
                DELETE FROM sdg_project_memberships
                WHERE project_name = :project AND membership_id = :id
                """)
                .param("project", projectName)
                .param("id", membershipId)
                .update();
    }

    @Override
    public Optional<ProjectRole> resolveEffectiveRole(SdgPrincipal principal, String projectName) {
        Set<String> effectiveGroups = resolveEffectiveGroups(principal);
        List<MembershipRecord> memberships = listMemberships(projectName);
        return matchHighestRole(principal, effectiveGroups, memberships);
    }

    @Override
    public Set<String> listMemberProjects(SdgPrincipal principal) {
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

    @Override
    public void ensureDefaultGroupMemberships(String projectName) {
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

    @Override
    public CreatedApiToken createApiToken(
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

    @Override
    public Optional<ApiTokenRecord> authenticateApiToken(String rawToken) {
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

    @Override
    public List<ApiTokenRecord> listApiTokens(String ownerUserIdOrNullForAll) {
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

    @Override
    public void revokeApiToken(String tokenId) {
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
        combined.addAll(findTeamsForEmail(principal.email()));
        return combined;
    }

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

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
