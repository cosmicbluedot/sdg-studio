package dev.sdg.server.security;

import dev.sdg.server.security.SecurityRepository.TeamRecord;
import dev.sdg.server.security.SecurityRepository.TeamSummaryRecord;
import dev.sdg.server.storage.PageResponse;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

import static dev.sdg.server.security.JdbcSecurityRepository.normalizeEmail;
import static dev.sdg.server.security.JdbcSecurityRepository.normalizeTeamName;
import static dev.sdg.server.security.JdbcSecurityRepository.truncate;

/**
 * Package-private JDBC delegate for DB-managed internal teams ({@code sdg_teams} and
 * {@code sdg_team_members}) and default starter team bootstrap seeding.
 */
final class JdbcTeamRepository {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final boolean useAnsiFetch;

    JdbcTeamRepository(JdbcClient jdbc, TransactionTemplate tx, boolean useAnsiFetch) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.useAnsiFetch = useAnsiFetch;
    }

    List<TeamRecord> listTeams() {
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

    long countTeams() {
        Long cnt = jdbc.sql("SELECT COUNT(*) FROM sdg_teams").query(Long.class).single();
        return cnt != null ? cnt : 0L;
    }

    Optional<TeamRecord> findTeam(String teamName) {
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

    PageResponse<TeamSummaryRecord> listTeamsPage(String query, int page, int size) {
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

    PageResponse<String> listTeamMembersPage(String teamName, String query, int page, int size) {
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

    TeamRecord createTeam(String teamName, String description, String createdBy) {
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

    void deleteTeam(String teamName) {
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

    TeamRecord addTeamMember(String teamName, String userEmail, String addedBy) {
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

    TeamRecord removeTeamMember(String teamName, String userEmail) {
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

    Set<String> findTeamsForEmail(String email) {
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

    void ensureDefaultTeams() {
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
}
