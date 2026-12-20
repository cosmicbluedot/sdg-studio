package dev.sdg.server.security;

import dev.sdg.server.security.SecurityRepository.ApiTokenRecord;
import dev.sdg.server.security.SecurityRepository.CreatedApiToken;
import dev.sdg.server.security.SecurityRepository.MembershipRecord;
import dev.sdg.server.security.SecurityRepository.PrincipalType;
import dev.sdg.server.security.SecurityRepository.TeamRecord;
import dev.sdg.server.security.SecurityRepository.TeamSummaryRecord;
import dev.sdg.server.security.SecurityRepository.UserRecord;
import dev.sdg.server.storage.PageResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemorySecurityRepositoryTest {

    private InMemorySecurityRepository repo;

    @BeforeEach
    void setUp() {
        repo = new InMemorySecurityRepository();
    }

    @Test
    void upsertsListsPagesAndTogglesAppAdminForUsers() {
        // Create users with mixed-case email and null fallbacks
        UserRecord alice1 = repo.upsertUserOnLogin(
                "https://idp.example/realm", "sub-alice-1", "Alice@Corp.Example", "Alice Smith", false);
        UserRecord bob = repo.upsertUserOnLogin(
                "https://idp.example/realm", "sub-bob", "bob@corp.example", "Bob Jones", true);
        UserRecord fallbackSubject = repo.upsertUserOnLogin(null, "svc-account", null, null, false);
        UserRecord fallbackUnknown = repo.upsertUserOnLogin(null, null, null, null, false);

        assertThat(alice1.email()).isEqualTo("alice@corp.example");
        assertThat(alice1.appAdmin()).isFalse();
        assertThat(fallbackSubject.issuer()).isEqualTo("local");
        assertThat(fallbackSubject.email()).isEqualTo("svc-account");
        assertThat(fallbackSubject.displayName()).isEqualTo("svc-account");
        assertThat(fallbackUnknown.email()).isEqualTo("unknown");
        assertThat(fallbackUnknown.subject()).isEqualTo("unknown");

        // Re-login reconciles same (issuer, email): keeps userId & createdAt, promotes appAdmin, updates subject & displayName
        UserRecord alice2 = repo.upsertUserOnLogin(
                "https://idp.example/realm", "sub-alice-2", "ALICE@corp.example", "Alice Updated", true);
        assertThat(alice2.userId()).isEqualTo(alice1.userId());
        assertThat(alice2.createdAt()).isEqualTo(alice1.createdAt());
        assertThat(alice2.subject()).isEqualTo("sub-alice-2");
        assertThat(alice2.displayName()).isEqualTo("Alice Updated");
        assertThat(alice2.appAdmin()).isTrue();

        // Re-login with null displayName and appAdmin=false retains displayName and sticky appAdmin=true
        UserRecord alice3 = repo.upsertUserOnLogin(
                "https://idp.example/realm", "sub-alice-3", "alice@corp.example", null, false);
        assertThat(alice3.displayName()).isEqualTo("Alice Updated");
        assertThat(alice3.appAdmin()).isTrue();

        // Count, findById, sorted listUsers
        assertThat(repo.countUsers()).isEqualTo(4L);
        assertThat(repo.findUserById(bob.userId())).isPresent().get().extracting(UserRecord::email).isEqualTo("bob@corp.example");
        assertThat(repo.findUserById("does-not-exist")).isEmpty();
        assertThat(repo.listUsers()).extracting(UserRecord::email)
                .containsExactly("alice@corp.example", "bob@corp.example", "svc-account", "unknown");

        // Paginated search by email, displayName, and appAdminOnly
        PageResponse<UserRecord> page0 = repo.listUsersPage(null, null, 0, 2);
        assertThat(page0.items()).hasSize(2);
        assertThat(page0.totalElements()).isEqualTo(4L);
        assertThat(page0.totalPages()).isEqualTo(2);

        PageResponse<UserRecord> byName = repo.listUsersPage("jones", false, 0, 10);
        assertThat(byName.items()).extracting(UserRecord::email).containsExactly("bob@corp.example");

        PageResponse<UserRecord> adminsOnly = repo.listUsersPage("", true, 0, 10);
        assertThat(adminsOnly.items()).extracting(UserRecord::email)
                .containsExactly("alice@corp.example", "bob@corp.example");

        // Toggle appAdmin off and back on
        UserRecord demoted = repo.setUserAppAdmin(alice1.userId(), false);
        assertThat(demoted.appAdmin()).isFalse();
        assertThat(repo.findUserById(alice1.userId())).get().extracting(UserRecord::appAdmin).isEqualTo(false);

        UserRecord promoted = repo.setUserAppAdmin(alice1.userId(), true);
        assertThat(promoted.appAdmin()).isTrue();

        assertThatThrownBy(() -> repo.setUserAppAdmin("missing-user-id", true))
                .isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("User not found");
    }

    @Test
    void managesTeamCrudMembersPaginationDefaultsAndCascadeDelete() {
        // Default teams seeded once, then idempotent on second call
        repo.ensureDefaultTeams();
        assertThat(repo.countTeams()).isEqualTo(4L);
        assertThat(repo.findTeamsForEmail("LEAD@sdg.local")).containsExactly("sdg-project-leads");
        assertThat(repo.findTeamsForEmail("  dev@sdg.local  ")).containsExactly("sdg-editors");
        assertThat(repo.findTeamsForEmail(null)).isEmpty();
        assertThat(repo.findTeamsForEmail("   ")).isEmpty();

        repo.createTeam("Payments Team!", "  Handles billing pipelines  ", "admin@sdg.local");
        repo.ensureDefaultTeams(); // must not overwrite or duplicate when non-empty
        assertThat(repo.countTeams()).isEqualTo(5L);

        TeamRecord payments = repo.findTeam("payments-team-").orElseThrow();
        assertThat(payments.description()).isEqualTo("Handles billing pipelines");
        assertThat(payments.createdBy()).isEqualTo("admin@sdg.local");

        // Null description & createdBy fallbacks
        TeamRecord ops = repo.createTeam("ops-team", null, null);
        assertThat(ops.description()).isEmpty();
        assertThat(ops.createdBy()).isEqualTo("system");

        // Duplicate team name rejected (case-insensitive normalization)
        assertThatThrownBy(() -> repo.createTeam("OPS-TEAM", "dup", "admin"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("already exists");

        // Add, deduplicate, sort, paginate, and remove team members
        repo.addTeamMember("ops-team", "Zoe@Corp.Example", "admin");
        repo.addTeamMember("ops-team", "adam@corp.example", "admin");
        repo.addTeamMember("ops-team", "ADAM@corp.example", "admin"); // deduplicated
        TeamRecord withMembers = repo.addTeamMember("ops-team", "maya@corp.example", "admin");
        assertThat(withMembers.members())
                .containsExactly("adam@corp.example", "maya@corp.example", "zoe@corp.example");

        assertThat(repo.findTeamsForEmail("adam@corp.example")).containsExactly("ops-team");

        PageResponse<String> memberSlice = repo.listTeamMembersPage("ops-team", "", 0, 2);
        assertThat(memberSlice.items()).containsExactly("adam@corp.example", "maya@corp.example");
        assertThat(memberSlice.totalElements()).isEqualTo(3L);

        PageResponse<String> memberFiltered = repo.listTeamMembersPage("ops-team", "ZOE", 0, 10);
        assertThat(memberFiltered.items()).containsExactly("zoe@corp.example");

        TeamRecord afterRemove = repo.removeTeamMember("ops-team", "MAYA@corp.example");
        assertThat(afterRemove.members()).containsExactly("adam@corp.example", "zoe@corp.example");

        // Unknown team errors
        assertThatThrownBy(() -> repo.addTeamMember("ghost-team", "x@y.com", "admin"))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> repo.removeTeamMember("ghost-team", "x@y.com"))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> repo.listTeamMembersPage("ghost-team", null, 0, 10))
                .isInstanceOf(NoSuchElementException.class);

        // Bind ops-team to two projects and verify listTeamsPage counts projects + members
        repo.upsertMembership("proj-a", PrincipalType.GROUP, "ops-team", ProjectRole.EDITOR, "admin");
        repo.upsertMembership("proj-b", PrincipalType.GROUP, "ops-team", ProjectRole.PROJECT_ADMIN, "admin");
        repo.upsertMembership("proj-a", PrincipalType.USER, "adam@corp.example", ProjectRole.VIEWER, "admin");

        PageResponse<TeamSummaryRecord> teamSearchByName = repo.listTeamsPage("ops", 0, 10);
        assertThat(teamSearchByName.items()).singleElement().satisfies(ts -> {
            assertThat(ts.teamName()).isEqualTo("ops-team");
            assertThat(ts.memberCount()).isEqualTo(2L);
            assertThat(ts.projectCount()).isEqualTo(2L);
        });

        PageResponse<TeamSummaryRecord> teamSearchByDesc = repo.listTeamsPage("billing pipelines", 0, 10);
        assertThat(teamSearchByDesc.items()).extracting(TeamSummaryRecord::teamName).containsExactly("payments-team-");

        // Deleting ops-team removes team AND cascades removal of GROUP memberships for ops-team only
        repo.deleteTeam("ops-team");
        assertThat(repo.findTeam("ops-team")).isEmpty();
        assertThat(repo.listMemberships("proj-b")).isEmpty();
        assertThat(repo.listMemberships("proj-a")).singleElement().satisfies(m -> {
            assertThat(m.principalType()).isEqualTo(PrincipalType.USER);
            assertThat(m.principalId()).isEqualTo("adam@corp.example");
        });
    }

    @Test
    void managesProjectMembershipsEffectiveRoleResolutionAdminQueriesAndDefaultGrants() {
        repo.createTeam("data-eng", "Data engineers", "admin");
        repo.addTeamMember("data-eng", "carol@corp.example", "admin");

        // Grant USER and GROUP memberships (including Keycloak leading slash and null grantedBy)
        MembershipRecord mUser = repo.upsertMembership(
                "analytics", PrincipalType.USER, "Carol@Corp.Example", ProjectRole.VIEWER, null);
        MembershipRecord mGroup = repo.upsertMembership(
                "analytics", PrincipalType.GROUP, "/data-eng", ProjectRole.EDITOR, "lead@corp.example");
        MembershipRecord mAdmin = repo.upsertMembership(
                "analytics", PrincipalType.GROUP, "idp-owners", ProjectRole.PROJECT_ADMIN, "lead@corp.example");
        repo.upsertMembership("ledger", PrincipalType.USER, "carol@corp.example", ProjectRole.PROJECT_ADMIN, "admin");
        repo.upsertMembership("sandbox", PrincipalType.GROUP, "data-eng", ProjectRole.RUNNER, "admin");

        assertThat(mUser.grantedBy()).isEqualTo("system");
        assertThat(mGroup.principalId()).isEqualTo("data-eng");
        assertThat(repo.countProjectAdmins("analytics")).isEqualTo(1L);
        assertThat(repo.countProjectAdmins("unknown-project")).isZero();

        // Upserting existing (project, principalType, principalId) keeps the same membershipId and updates role
        MembershipRecord upgradedUser = repo.upsertMembership(
                "analytics", PrincipalType.USER, "carol@corp.example", ProjectRole.RUNNER, "admin");
        assertThat(upgradedUser.membershipId()).isEqualTo(mUser.membershipId());
        assertThat(upgradedUser.role()).isEqualTo(ProjectRole.RUNNER);
        assertThat(repo.listMemberships("analytics")).hasSize(3);
        assertThat(repo.listAllMemberships()).hasSize(5);

        // Effective role takes highest across direct USER grant (RUNNER), internal DB team (EDITOR), and OIDC group (PROJECT_ADMIN)
        SdgPrincipal carolNoOidcGroups = new SdgPrincipal(
                "u-carol", "idp", "sub-carol", "carol@corp.example", "Carol",
                false, Set.of(), SdgPrincipal.AuthMethod.OIDC_SESSION, null, null);
        assertThat(repo.resolveEffectiveRole(carolNoOidcGroups, "analytics")).contains(ProjectRole.EDITOR);
        assertThat(repo.resolveEffectiveRole(carolNoOidcGroups, "ledger")).contains(ProjectRole.PROJECT_ADMIN);
        assertThat(repo.resolveEffectiveRole(carolNoOidcGroups, "sandbox")).contains(ProjectRole.RUNNER);
        assertThat(repo.resolveEffectiveRole(carolNoOidcGroups, "other")).isEmpty();

        assertThat(repo.listMemberProjects(carolNoOidcGroups))
                .containsExactlyInAnyOrder("analytics", "ledger", "sandbox");
        assertThat(repo.listAdministeredProjects(carolNoOidcGroups))
                .containsExactly("ledger");

        SdgPrincipal carolWithIdpOwnerGroup = new SdgPrincipal(
                "u-carol", "idp", "sub-carol", "carol@corp.example", "Carol",
                false, Set.of("/idp-owners"), SdgPrincipal.AuthMethod.OIDC_SESSION, null, null);
        assertThat(repo.resolveEffectiveRole(carolWithIdpOwnerGroup, "analytics")).contains(ProjectRole.PROJECT_ADMIN);
        assertThat(repo.listAdministeredProjects(carolWithIdpOwnerGroup))
                .containsExactlyInAnyOrder("analytics", "ledger");

        // Delete membership revokes access
        repo.deleteMembership("analytics", mAdmin.membershipId());
        assertThat(repo.countProjectAdmins("analytics")).isZero();
        assertThat(repo.resolveEffectiveRole(carolWithIdpOwnerGroup, "analytics")).contains(ProjectRole.EDITOR);

        // Exercise ALL branches of ensureDefaultGroupMemberships + idempotency
        repo.ensureDefaultGroupMemberships("live-pg-mysql-multi-db");
        repo.ensureDefaultGroupMemberships("enterprise-invariants");
        repo.ensureDefaultGroupMemberships("ecommerce-postgres");
        repo.ensureDefaultGroupMemberships("banking-db2-zos");
        repo.ensureDefaultGroupMemberships("orders-sqlserver");
        repo.ensureDefaultGroupMemberships("enterprise-multi-db");
        repo.ensureDefaultGroupMemberships("custom-new-project");

        assertThat(repo.listMemberships("live-pg-mysql-multi-db")).hasSize(4);
        assertThat(repo.listMemberships("enterprise-invariants")).hasSize(4);
        assertThat(repo.listMemberships("ecommerce-postgres")).hasSize(3);
        assertThat(repo.listMemberships("banking-db2-zos")).singleElement()
                .extracting(MembershipRecord::principalId, MembershipRecord::role)
                .containsExactly("sdg-auditors", ProjectRole.VIEWER);
        assertThat(repo.listMemberships("orders-sqlserver")).hasSize(2);
        assertThat(repo.listMemberships("enterprise-multi-db")).singleElement()
                .extracting(MembershipRecord::principalId, MembershipRecord::role)
                .containsExactly("sdg-qa-runners", ProjectRole.RUNNER);
        assertThat(repo.listMemberships("custom-new-project")).singleElement()
                .extracting(MembershipRecord::principalId, MembershipRecord::role)
                .containsExactly("sdg-project-leads", ProjectRole.PROJECT_ADMIN);

        // Calling ensureDefaultGroupMemberships again on already-populated project is a no-op
        repo.ensureDefaultGroupMemberships("banking-db2-zos");
        assertThat(repo.listMemberships("banking-db2-zos")).hasSize(1);
    }

    @Test
    void createsAuthenticatesListsRevokesAndExpiresApiTokens() {
        Instant future = Instant.now().plus(30, ChronoUnit.DAYS);
        Instant past = Instant.now().minus(5, ChronoUnit.MINUTES);

        CreatedApiToken scoped = repo.createApiToken("ci-runner", "owner-1", "  my-project  ", ProjectRole.RUNNER, future);
        CreatedApiToken globalNoExpiry = repo.createApiToken("global-admin", "owner-1", "   ", ProjectRole.PROJECT_ADMIN, null);
        CreatedApiToken otherOwner = repo.createApiToken("other-viewer", "owner-2", null, ProjectRole.VIEWER, future);
        CreatedApiToken expired = repo.createApiToken("expired-tok", "owner-2", "my-project", ProjectRole.EDITOR, past);

        assertThat(scoped.plaintextSecret()).startsWith(ApiTokenGenerator.PREFIX);
        assertThat(scoped.token().projectScope()).isEqualTo("my-project");
        assertThat(globalNoExpiry.token().projectScope()).isNull();

        // Authenticate valid active tokens (both with future expiry and null expiry)
        Optional<ApiTokenRecord> authScoped = repo.authenticateApiToken(scoped.plaintextSecret());
        assertThat(authScoped).isPresent().get().satisfies(rec -> {
            assertThat(rec.tokenId()).isEqualTo(scoped.token().tokenId());
            assertThat(rec.role()).isEqualTo(ProjectRole.RUNNER);
            assertThat(rec.projectScope()).isEqualTo("my-project");
        });
        assertThat(repo.authenticateApiToken(globalNoExpiry.plaintextSecret())).isPresent();

        // Reject expired, null, non-prefixed, and unknown tokens
        assertThat(repo.authenticateApiToken(expired.plaintextSecret())).isEmpty();
        assertThat(repo.authenticateApiToken(null)).isEmpty();
        assertThat(repo.authenticateApiToken("not-a-pat-token")).isEmpty();
        assertThat(repo.authenticateApiToken(ApiTokenGenerator.PREFIX + "nonexistent_secret_value")).isEmpty();

        // List all vs filtered by owner
        List<ApiTokenRecord> all = repo.listApiTokens(null);
        assertThat(all).hasSize(4);
        assertThat(repo.listApiTokens("   ")).hasSize(4);
        assertThat(repo.listApiTokens("owner-1")).hasSize(2)
                .allSatisfy(t -> assertThat(t.ownerUserId()).isEqualTo("owner-1"));
        assertThat(repo.listApiTokens("owner-2")).hasSize(2)
                .allSatisfy(t -> assertThat(t.ownerUserId()).isEqualTo("owner-2"));
        assertThat(repo.listApiTokens("unknown-owner")).isEmpty();

        // Revoke scoped token -> immediately fails authentication while other tokens stay valid
        repo.revokeApiToken(scoped.token().tokenId());
        assertThat(repo.authenticateApiToken(scoped.plaintextSecret())).isEmpty();
        assertThat(repo.authenticateApiToken(otherOwner.plaintextSecret())).isPresent();

        ApiTokenRecord revokedView = repo.listApiTokens("owner-1").stream()
                .filter(t -> t.tokenId().equals(scoped.token().tokenId()))
                .findFirst().orElseThrow();
        assertThat(revokedView.revokedAt()).isNotNull();
        assertThat(revokedView.isActive(Instant.now())).isFalse();

        // Revoking unknown tokenId is a safe no-op
        repo.revokeApiToken("nonexistent-token-id");
        assertThat(repo.authenticateApiToken(otherOwner.plaintextSecret())).isPresent();
    }
}
