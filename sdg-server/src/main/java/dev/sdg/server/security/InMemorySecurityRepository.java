package dev.sdg.server.security;

import dev.sdg.server.storage.PageResponse;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory implementation of {@link SecurityRepository} used when running in local filesystem mode.
 */
public class InMemorySecurityRepository implements SecurityRepository {

    private final Map<String, UserRecord> usersByKey = new ConcurrentHashMap<>();
    private final Map<String, TeamRecord> teamsByName = new ConcurrentHashMap<>();
    private final Map<String, List<MembershipRecord>> membershipsByProject = new ConcurrentHashMap<>();
    private final Map<String, StoredToken> tokensByHash = new ConcurrentHashMap<>();

    private record StoredToken(ApiTokenRecord record, String hash) {}

    @Override
    public UserRecord upsertUserOnLogin(
            String issuer, String subject, String email, String displayName, boolean appAdmin
    ) {
        String safeIssuer = issuer != null ? issuer : "local";
        String safeEmail = email != null ? email.toLowerCase(Locale.ROOT) : (subject != null ? subject : "unknown");
        String safeSubject = subject != null ? subject : safeEmail;
        String key = safeIssuer + "::" + safeEmail;
        Instant now = Instant.now();
        return usersByKey.compute(key, (_, existing) -> {
            if (existing != null) {
                return new UserRecord(
                        existing.userId(), safeIssuer, safeSubject, safeEmail,
                        displayName != null ? displayName : existing.displayName(),
                        existing.appAdmin() || appAdmin,
                        existing.createdAt(), now
                );
            }
            return new UserRecord(
                    UUID.randomUUID().toString(),
                    safeIssuer, safeSubject, safeEmail,
                    displayName != null ? displayName : safeEmail,
                    appAdmin, now, now
            );
        });
    }

    @Override
    public List<UserRecord> listUsers() {
        return usersByKey.values().stream()
                .sorted(Comparator.comparing(UserRecord::email))
                .toList();
    }

    @Override
    public Optional<UserRecord> findUserById(String userId) {
        return usersByKey.values().stream().filter(u -> u.userId().equals(userId)).findFirst();
    }

    @Override
    public long countUsers() {
        return usersByKey.size();
    }

    @Override
    public PageResponse<UserRecord> listUsersPage(String query, Boolean appAdminOnly, int page, int size) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<UserRecord> filtered = listUsers().stream()
                .filter(u -> q.isEmpty()
                        || (u.email() != null && u.email().toLowerCase(Locale.ROOT).contains(q))
                        || (u.displayName() != null && u.displayName().toLowerCase(Locale.ROOT).contains(q)))
                .filter(u -> !Boolean.TRUE.equals(appAdminOnly) || u.appAdmin())
                .toList();
        return PageResponse.sliceList(filtered, page, size);
    }

    @Override
    public UserRecord setUserAppAdmin(String userId, boolean appAdmin) {
        for (Map.Entry<String, UserRecord> e : usersByKey.entrySet()) {
            UserRecord u = e.getValue();
            if (u.userId().equals(userId)) {
                UserRecord updated = new UserRecord(
                        u.userId(), u.issuer(), u.subject(), u.email(), u.displayName(),
                        appAdmin, u.createdAt(), u.lastLoginAt());
                usersByKey.put(e.getKey(), updated);
                return updated;
            }
        }
        throw new NoSuchElementException("User not found: " + userId);
    }

    // ---- Internal Teams ----

    @Override
    public List<TeamRecord> listTeams() {
        return teamsByName.values().stream()
                .sorted(Comparator.comparing(TeamRecord::teamName))
                .toList();
    }

    @Override
    public long countTeams() {
        return teamsByName.size();
    }

    @Override
    public Optional<TeamRecord> findTeam(String teamName) {
        return Optional.ofNullable(teamsByName.get(JdbcSecurityRepository.normalizeTeamName(teamName)));
    }

    @Override
    public PageResponse<TeamSummaryRecord> listTeamsPage(String query, int page, int size) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<MembershipRecord> allMem = listAllMemberships();
        List<TeamSummaryRecord> filtered = listTeams().stream()
                .filter(t -> q.isEmpty()
                        || t.teamName().toLowerCase(Locale.ROOT).contains(q)
                        || (t.description() != null && t.description().toLowerCase(Locale.ROOT).contains(q)))
                .map(t -> {
                    long projCnt = allMem.stream()
                            .filter(m -> m.principalType() == PrincipalType.GROUP
                                    && m.principalId().equalsIgnoreCase(t.teamName()))
                            .map(MembershipRecord::projectName)
                            .distinct()
                            .count();
                    return new TeamSummaryRecord(
                            t.teamName(), t.description(), t.createdBy(), t.createdAt(),
                            t.members().size(), projCnt
                    );
                })
                .toList();
        return PageResponse.sliceList(filtered, page, size);
    }

    @Override
    public PageResponse<String> listTeamMembersPage(String teamName, String query, int page, int size) {
        TeamRecord t = findTeam(teamName).orElseThrow(() -> new NoSuchElementException("Team not found: " + teamName));
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<String> filtered = t.members().stream()
                .filter(m -> q.isEmpty() || m.toLowerCase(Locale.ROOT).contains(q))
                .toList();
        return PageResponse.sliceList(filtered, page, size);
    }

    @Override
    public synchronized TeamRecord createTeam(String teamName, String description, String createdBy) {
        String norm = JdbcSecurityRepository.normalizeTeamName(teamName);
        if (teamsByName.containsKey(norm)) {
            throw new IllegalArgumentException("Team '" + norm + "' already exists");
        }
        TeamRecord created = new TeamRecord(
                norm, description != null ? description.trim() : "",
                createdBy != null ? createdBy : "system", Instant.now(), List.of()
        );
        teamsByName.put(norm, created);
        return created;
    }

    @Override
    public synchronized void deleteTeam(String teamName) {
        String norm = JdbcSecurityRepository.normalizeTeamName(teamName);
        teamsByName.remove(norm);
        membershipsByProject.replaceAll((_, list) -> list.stream()
                .filter(m -> !(m.principalType() == PrincipalType.GROUP && m.principalId().equalsIgnoreCase(norm)))
                .toList());
    }

    @Override
    public synchronized TeamRecord addTeamMember(String teamName, String userEmail, String addedBy) {
        String normTeam = JdbcSecurityRepository.normalizeTeamName(teamName);
        String normEmail = JdbcSecurityRepository.normalizeEmail(userEmail);
        TeamRecord existing = teamsByName.get(normTeam);
        if (existing == null) throw new NoSuchElementException("Team not found: " + normTeam);
        Set<String> members = new TreeSet<>(existing.members());
        members.add(normEmail);
        TeamRecord updated = new TeamRecord(
                existing.teamName(), existing.description(), existing.createdBy(),
                existing.createdAt(), List.copyOf(members)
        );
        teamsByName.put(normTeam, updated);
        return updated;
    }

    @Override
    public synchronized TeamRecord removeTeamMember(String teamName, String userEmail) {
        String normTeam = JdbcSecurityRepository.normalizeTeamName(teamName);
        String normEmail = JdbcSecurityRepository.normalizeEmail(userEmail);
        TeamRecord existing = teamsByName.get(normTeam);
        if (existing == null) throw new NoSuchElementException("Team not found: " + normTeam);
        List<String> remaining = existing.members().stream()
                .filter(m -> !m.equalsIgnoreCase(normEmail))
                .toList();
        TeamRecord updated = new TeamRecord(
                existing.teamName(), existing.description(), existing.createdBy(),
                existing.createdAt(), remaining
        );
        teamsByName.put(normTeam, updated);
        return updated;
    }

    @Override
    public Set<String> findTeamsForEmail(String email) {
        if (email == null || email.isBlank()) return Set.of();
        String norm = email.trim().toLowerCase(Locale.ROOT);
        Set<String> out = new LinkedHashSet<>();
        for (TeamRecord t : teamsByName.values()) {
            if (t.members().stream().anyMatch(m -> m.equalsIgnoreCase(norm))) {
                out.add(t.teamName());
            }
        }
        return out;
    }

    @Override
    public synchronized void ensureDefaultTeams() {
        if (!teamsByName.isEmpty()) return;
        createTeam("sdg-project-leads", "Project leads with PROJECT_ADMIN ownership on assigned projects", "system");
        addTeamMember("sdg-project-leads", "lead@sdg.local", "system");
        createTeam("sdg-editors", "Data engineers editing schema rules, templates, and PII policies", "system");
        addTeamMember("sdg-editors", "dev@sdg.local", "system");
        createTeam("sdg-qa-runners", "QA engineers running Generate & Copy/Mask pipelines (PII locked)", "system");
        addTeamMember("sdg-qa-runners", "qa@sdg.local", "system");
        createTeam("sdg-auditors", "Read-only compliance & security auditors", "system");
        addTeamMember("sdg-auditors", "auditor@sdg.local", "system");
    }

    // ---- Project Memberships ----

    @Override
    public List<MembershipRecord> listMemberships(String projectName) {
        return List.copyOf(membershipsByProject.getOrDefault(projectName, List.of()));
    }

    @Override
    public List<MembershipRecord> listAllMemberships() {
        return membershipsByProject.values().stream()
                .flatMap(Collection::stream)
                .sorted(Comparator.comparing(MembershipRecord::projectName)
                        .thenComparing(m -> m.principalType().name())
                        .thenComparing(MembershipRecord::principalId))
                .toList();
    }

    @Override
    public long countProjectAdmins(String projectName) {
        return membershipsByProject.getOrDefault(projectName, List.of()).stream()
                .filter(m -> m.role() == ProjectRole.PROJECT_ADMIN)
                .count();
    }

    @Override
    public Set<String> listAdministeredProjects(SdgPrincipal principal) {
        Set<String> groups = effectiveGroups(principal);
        Set<String> out = new LinkedHashSet<>();
        membershipsByProject.forEach((proj, list) -> {
            boolean isAdmin = list.stream()
                    .anyMatch(m -> m.role() == ProjectRole.PROJECT_ADMIN
                            && JdbcSecurityRepository.matchesPrincipal(principal, groups, m));
            if (isAdmin) out.add(proj);
        });
        return out;
    }

    @Override
    public synchronized MembershipRecord upsertMembership(
            String projectName,
            PrincipalType principalType,
            String principalId,
            ProjectRole role,
            String grantedBy
    ) {
        String norm = JdbcSecurityRepository.normalizePrincipalId(principalType, principalId);
        List<MembershipRecord> list = new ArrayList<>(membershipsByProject.getOrDefault(projectName, List.of()));
        String id = UUID.randomUUID().toString();
        for (int i = 0; i < list.size(); i++) {
            MembershipRecord m = list.get(i);
            if (m.principalType() == principalType && m.principalId().equalsIgnoreCase(norm)) {
                id = m.membershipId();
                list.remove(i);
                break;
            }
        }
        MembershipRecord created = new MembershipRecord(
                id, projectName, principalType, norm, role,
                grantedBy != null ? grantedBy : "system", Instant.now()
        );
        list.add(created);
        list.sort(Comparator.comparing((MembershipRecord m) -> m.principalType().name())
                .thenComparing(MembershipRecord::principalId));
        membershipsByProject.put(projectName, list);
        return created;
    }

    @Override
    public synchronized void deleteMembership(String projectName, String membershipId) {
        List<MembershipRecord> list = new ArrayList<>(membershipsByProject.getOrDefault(projectName, List.of()));
        list.removeIf(m -> m.membershipId().equals(membershipId));
        membershipsByProject.put(projectName, list);
    }

    @Override
    public Optional<ProjectRole> resolveEffectiveRole(SdgPrincipal principal, String projectName) {
        return JdbcSecurityRepository.matchHighestRole(
                principal, effectiveGroups(principal), membershipsByProject.getOrDefault(projectName, List.of()));
    }

    @Override
    public Set<String> listMemberProjects(SdgPrincipal principal) {
        Set<String> groups = effectiveGroups(principal);
        Set<String> out = new LinkedHashSet<>();
        membershipsByProject.forEach((proj, list) -> {
            if (JdbcSecurityRepository.matchHighestRole(principal, groups, list).isPresent()) {
                out.add(proj);
            }
        });
        return out;
    }

    @Override
    public void ensureDefaultGroupMemberships(String projectName) {
        if (!membershipsByProject.getOrDefault(projectName, List.of()).isEmpty()) return;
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
            String tokenName, String ownerUserId, String projectScope, ProjectRole role, Instant expiresAt
    ) {
        String plaintext = ApiTokenGenerator.generatePlaintextToken();
        String hash = ApiTokenGenerator.hashToken(plaintext);
        ApiTokenRecord rec = new ApiTokenRecord(
                UUID.randomUUID().toString(), tokenName, ownerUserId,
                (projectScope != null && !projectScope.isBlank()) ? projectScope.trim() : null,
                role, expiresAt, null, Instant.now()
        );
        tokensByHash.put(hash, new StoredToken(rec, hash));
        return new CreatedApiToken(rec, plaintext);
    }

    @Override
    public Optional<ApiTokenRecord> authenticateApiToken(String rawToken) {
        if (rawToken == null || !rawToken.startsWith(ApiTokenGenerator.PREFIX)) return Optional.empty();
        String hash = ApiTokenGenerator.hashToken(rawToken);
        StoredToken found = tokensByHash.get(hash);
        if (found == null || !ApiTokenGenerator.constantTimeHashEquals(found.hash(), hash)) return Optional.empty();
        return found.record().isActive(Instant.now()) ? Optional.of(found.record()) : Optional.empty();
    }

    @Override
    public List<ApiTokenRecord> listApiTokens(String ownerUserIdOrNullForAll) {
        return tokensByHash.values().stream()
                .map(StoredToken::record)
                .filter(t -> ownerUserIdOrNullForAll == null || ownerUserIdOrNullForAll.isBlank()
                        || ownerUserIdOrNullForAll.equals(t.ownerUserId()))
                .sorted(Comparator.comparing(ApiTokenRecord::createdAt).reversed())
                .toList();
    }

    @Override
    public void revokeApiToken(String tokenId) {
        tokensByHash.replaceAll((_, v) -> {
            if (!v.record().tokenId().equals(tokenId)) return v;
            ApiTokenRecord r = v.record();
            return new StoredToken(
                    new ApiTokenRecord(r.tokenId(), r.tokenName(), r.ownerUserId(), r.projectScope(),
                            r.role(), r.expiresAt(), Instant.now(), r.createdAt()),
                    v.hash()
            );
        });
    }

    private Set<String> effectiveGroups(SdgPrincipal principal) {
        Set<String> combined = new LinkedHashSet<>(principal.normalizedGroups());
        combined.addAll(findTeamsForEmail(principal.email()));
        return combined;
    }
}
