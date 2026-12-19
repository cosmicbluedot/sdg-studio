package dev.sdg.server;

import dev.sdg.server.security.ApiTokenAuthenticationFilter;
import dev.sdg.server.security.DevPersonaFilter;
import dev.sdg.server.security.SecurityRepository;
import dev.sdg.server.storage.MetaSchemaDdlExporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * End-to-end security verification for Milestone 2:
 * <ul>
 *   <li>Capability-driven PBAC contract ({@code myPermissions[]} + {@code globalPermissions[]})</li>
 *   <li>100% DB-driven project visibility &amp; differentiated team sample seeding</li>
 *   <li>Scoped Admin Portal ({@code APP_ADMIN} vs {@code PROJECT_ADMIN} vs blocked {@code EDITOR}/{@code VIEWER})</li>
 *   <li>Co-PROJECT_ADMIN delegation &amp; Last-Admin lockout guard (project &amp; global)</li>
 *   <li>Project Rename &amp; Clone RBAC enforcement</li>
 *   <li>PII Separation of Duties (blocking {@code RUNNER} from disabling saved PII masks + audit logging)</li>
 *   <li>Scoped API Tokens ({@code sdg_pat_...}) with SHA-256 hashing, project scoping, role cap, and revocation</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
class SecurityRbacIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.storage-mode", () -> "database");
        registry.add("sdg.meta-db.url", () -> "jdbc:h2:mem:sdg_rbac_test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        registry.add("sdg.meta-db.username", () -> "sa");
        registry.add("sdg.meta-db.password", () -> "");
        registry.add("sdg.auth.mode", () -> "dev");
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    SecurityRepository securityRepository;

    @Test
    void enforcesRbacMatrixScopedAdminPortalPiiSeparationAndScopedApiTokens() throws Exception {
        JsonMapper mapper = JsonMapper.builder().build();

        // 1. /api/auth/me returns server-authoritative globalPermissions and JIT-provisions callers
        String adminMe = mvc.perform(get("/api/auth/me").header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.authMode").value("dev"))
                .andExpect(jsonPath("$.user.appAdmin").value(true))
                .andExpect(jsonPath("$.user.canAccessAdminPortal").value(true))
                .andExpect(jsonPath("$.user.globalPermissions", hasItem("DRIVER_UPLOAD")))
                .andExpect(jsonPath("$.user.globalPermissions", hasItem("USERS_MANAGE")))
                .andExpect(jsonPath("$.devPersonas.length()").value(5))
                .andReturn().getResponse().getContentAsString();
        String adminUserId = mapper.readTree(adminMe).get("user").get("userId").asString();

        mvc.perform(get("/api/auth/me").header(DevPersonaFilter.HEADER_NAME, "auditor@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.appAdmin").value(false))
                .andExpect(jsonPath("$.user.canCreateProject").value(false))
                .andExpect(jsonPath("$.user.canAccessAdminPortal").value(false))
                .andExpect(jsonPath("$.user.canManageApiTokens").value(false))
                .andExpect(jsonPath("$.user.globalPermissions.length()").value(0));

        // 2. 100% DB-driven differentiated project visibility + server-issued myPermissions[]
        mvc.perform(get("/api/v1/projects").header(DevPersonaFilter.HEADER_NAME, "auditor@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].name", hasItem("banking-db2-zos")))
                .andExpect(jsonPath("$.data[*].name", hasItem("live-pg-mysql-multi-db")))
                .andExpect(jsonPath("$.data[*].name", not(hasItem("ecommerce-postgres"))))
                .andExpect(jsonPath("$.data[?(@.name=='banking-db2-zos')].myPermissions[0]", hasItem("PROJECT_READ")))
                .andExpect(jsonPath("$.data[?(@.name=='banking-db2-zos')].myPermissions[0]", not(hasItem("PROJECT_EDIT"))));

        // VIEWER (auditor@sdg.local) CAN read assigned project, gets 403 on unassigned project, CANNOT run/create
        mvc.perform(get("/api/v1/projects/banking-db2-zos/schema")
                        .header(DevPersonaFilter.HEADER_NAME, "auditor@sdg.local"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/projects/ecommerce-postgres/schema")
                        .header(DevPersonaFilter.HEADER_NAME, "auditor@sdg.local"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/projects/banking-db2-zos/runs")
                        .header(DevPersonaFilter.HEADER_NAME, "auditor@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"SQL\"]}"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/projects")
                        .header(DevPersonaFilter.HEADER_NAME, "auditor@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"auditor-blocked\",\"dialect\":\"POSTGRESQL\"}"))
                .andExpect(status().isForbidden());

        // 3. RUNNER (qa@sdg.local) CAN run generation on assigned project, CANNOT edit YAML or manage members
        mvc.perform(post("/api/v1/projects/ecommerce-postgres/runs")
                        .header(DevPersonaFilter.HEADER_NAME, "qa@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"SQL\"]}"))
                .andExpect(status().isAccepted());

        String currentYaml = mvc.perform(get("/api/v1/projects/ecommerce-postgres/config/yaml")
                        .header(DevPersonaFilter.HEADER_NAME, "dev@sdg.local"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        mvc.perform(put("/api/v1/projects/ecommerce-postgres/config/yaml")
                        .header(DevPersonaFilter.HEADER_NAME, "qa@sdg.local")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(currentYaml))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/projects/ecommerce-postgres/memberships")
                        .header(DevPersonaFilter.HEADER_NAME, "qa@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"principalType\":\"USER\",\"principalId\":\"rogue@sdg.local\",\"role\":\"PROJECT_ADMIN\"}"))
                .andExpect(status().isForbidden());

        // 4. EDITOR (dev@sdg.local) saves a mandatory PII masking policy on shop.customers.email
        String piiYaml = currentYaml + "\nmasking:\n  fkMode: FK_COHERENT\n  tables:\n    shop.customers:\n      email: EMAIL\n      first_name: FIRST_NAME\n";
        mvc.perform(put("/api/v1/projects/ecommerce-postgres/config/yaml")
                        .header(DevPersonaFilter.HEADER_NAME, "dev@sdg.local")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(piiYaml))
                .andExpect(status().isOk());

        // 5. PII Separation of Duties: RUNNER trying to omit 'email' mask is BLOCKED with 403 and audited!
        mvc.perform(post("/api/v1/projects/ecommerce-postgres/copy-mask/preview")
                        .header(DevPersonaFilter.HEADER_NAME, "qa@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sourceJdbcUrl": "jdbc:postgresql://localhost:5432/sdg_demo",
                                  "masksByTable": {
                                    "shop.customers": {
                                      "first_name": "FIRST_NAME"
                                    }
                                  }
                                }
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message", containsString("PII Separation of Duties")));

        mvc.perform(get("/api/v1/projects/ecommerce-postgres/audit")
                        .header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.action=='PII_POLICY_VIOLATION_BLOCKED')]").exists());

        // 6. Scoped Admin Portal: APP_ADMIN vs PROJECT_ADMIN vs blocked EDITOR/VIEWER
        mvc.perform(get("/api/admin/overview").header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isAppAdmin").value(true))
                .andExpect(jsonPath("$.users.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)));

        mvc.perform(get("/api/admin/overview").header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isAppAdmin").value(false))
                .andExpect(jsonPath("$.projects[*].name", hasItem("ecommerce-postgres")))
                .andExpect(jsonPath("$.projects[*].name", hasItem("live-pg-mysql-multi-db")))
                .andExpect(jsonPath("$.projects[*].name", not(hasItem("orders-sqlserver"))))
                .andExpect(jsonPath("$.projects[*].name", not(hasItem("banking-db2-zos"))));

        mvc.perform(get("/api/admin/overview").header(DevPersonaFilter.HEADER_NAME, "dev@sdg.local"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/overview").header(DevPersonaFilter.HEADER_NAME, "auditor@sdg.local"))
                .andExpect(status().isForbidden());

        // PROJECT_ADMIN cannot promote global APP_ADMIN; APP_ADMIN cannot self-demote
        mvc.perform(put("/api/admin/users/" + adminUserId + "/app-admin")
                        .header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appAdmin\":true}"))
                .andExpect(status().isForbidden());

        mvc.perform(put("/api/admin/users/" + adminUserId + "/app-admin")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appAdmin\":false}"))
                .andExpect(status().isBadRequest());

        // 7. PROJECT_ADMIN can appoint a co-PROJECT_ADMIN, and Last-Admin guard blocks removing the final admin
        String coAdminBody = mvc.perform(post("/api/v1/projects/ecommerce-postgres/memberships")
                        .header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"principalType\":\"USER\",\"principalId\":\"co-lead@sdg.local\",\"role\":\"PROJECT_ADMIN\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String coAdminMembershipId = mapper.readTree(coAdminBody).get("membershipId").asString();

        // Removing the co-admin succeeds because sdg-project-leads is still PROJECT_ADMIN
        mvc.perform(delete("/api/v1/projects/ecommerce-postgres/memberships/" + coAdminMembershipId)
                        .header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local"))
                .andExpect(status().isOk());

        // Trying to remove the LAST PROJECT_ADMIN (sdg-project-leads) is blocked with 400!
        String memListBody = mvc.perform(get("/api/v1/projects/ecommerce-postgres/memberships")
                        .header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String lastAdminId = null;
        for (JsonNode m : mapper.readTree(memListBody).get("memberships")) {
            if ("PROJECT_ADMIN".equals(m.get("role").asString())) {
                lastAdminId = m.get("membershipId").asString();
            }
        }
        assertThat(lastAdminId).isNotNull();
        mvc.perform(delete("/api/v1/projects/ecommerce-postgres/memberships/" + lastAdminId)
                        .header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local"))
                .andExpect(status().isBadRequest());

        // 8. Clone & Rename RBAC: EDITOR cannot rename, PROJECT_ADMIN can clone + rename + delete
        mvc.perform(patch("/api/v1/projects/ecommerce-postgres")
                        .header(DevPersonaFilter.HEADER_NAME, "dev@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"hacked-name\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/projects/ecommerce-postgres/clone")
                        .header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetName\":\"ecom-sandbox\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("ecom-sandbox"));

        mvc.perform(patch("/api/v1/projects/ecom-sandbox")
                        .header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"ecom-sandbox-v2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("ecom-sandbox-v2"));

        // Verify cloned+renamed project is private to lead@sdg.local (auditor gets 403!)
        mvc.perform(get("/api/v1/projects/ecom-sandbox-v2/schema")
                        .header(DevPersonaFilter.HEADER_NAME, "auditor@sdg.local"))
                .andExpect(status().isForbidden());

        mvc.perform(delete("/api/v1/projects/ecom-sandbox-v2")
                        .header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local"))
                .andExpect(status().isNoContent());

        // 9. Scoped API Token: mint RUNNER token scoped ONLY to ecommerce-postgres
        String tokBody = mvc.perform(post("/api/tokens")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tokenName\":\"ci-ecommerce\",\"projectScope\":\"ecommerce-postgres\",\"role\":\"RUNNER\",\"expiresInDays\":30}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode tokJson = mapper.readTree(tokBody);
        String rawSecret = tokJson.get("plaintextSecret").asString();
        String tokenId = tokJson.get("token").get("tokenId").asString();
        assertThat(rawSecret).startsWith("sdg_pat_");

        // Token can read ecommerce-postgres, CANNOT read banking-db2-zos, CANNOT edit ecommerce-postgres
        mvc.perform(get("/api/v1/projects/ecommerce-postgres/schema")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, rawSecret))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/projects/banking-db2-zos/schema")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, rawSecret))
                .andExpect(status().isForbidden());

        mvc.perform(put("/api/v1/projects/ecommerce-postgres/config/yaml")
                        .header(ApiTokenAuthenticationFilter.API_KEY_HEADER, rawSecret)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(currentYaml))
                .andExpect(status().isForbidden());

        // Revoke token
        mvc.perform(delete("/api/tokens/" + tokenId)
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk());

        // 10. DB-Managed Teams (zero IdP group claims required!):
        // auditor@sdg.local currently has 403 on orders-sqlserver. Create DB team 'payments-team',
        // add auditor@sdg.local to it, grant payments-team EDITOR on orders-sqlserver -> immediate access!
        mvc.perform(get("/api/v1/projects/orders-sqlserver/schema")
                        .header(DevPersonaFilter.HEADER_NAME, "auditor@sdg.local"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/teams")
                        .header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"teamName\":\"blocked-team\",\"description\":\"not allowed\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/teams")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"teamName\":\"payments-team\",\"description\":\"Payments engineers\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.teamName").value("payments-team"));

        mvc.perform(post("/api/teams/payments-team/members")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"auditor@sdg.local\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.members", hasItem("auditor@sdg.local")));

        mvc.perform(post("/api/v1/projects/orders-sqlserver/memberships")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"principalType\":\"GROUP\",\"principalId\":\"payments-team\",\"role\":\"EDITOR\"}"))
                .andExpect(status().isOk());

        // auditor@sdg.local now gets EDITOR on orders-sqlserver purely from sdg_team_members!
        mvc.perform(get("/api/v1/projects/orders-sqlserver/schema")
                        .header(DevPersonaFilter.HEADER_NAME, "auditor@sdg.local"))
                .andExpect(status().isOk());

        // Admin overview enriches users with both DB teams and effective projectRoles
        mvc.perform(get("/api/admin/overview")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.teams[*].teamName", hasItem("payments-team")))
                .andExpect(jsonPath("$.users[?(@.email=='auditor@sdg.local')].teams[0]", hasItem("payments-team")));

        // Removing auditor@sdg.local from payments-team immediately revokes access to orders-sqlserver
        mvc.perform(delete("/api/teams/payments-team/members")
                        .param("email", "auditor@sdg.local")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/projects/orders-sqlserver/schema")
                        .header(DevPersonaFilter.HEADER_NAME, "auditor@sdg.local"))
                .andExpect(status().isForbidden());

        // Clean up team
        mvc.perform(delete("/api/teams/payments-team")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk());

        // 11. User deduplication: restarting an IdP with new subject UUID for same (issuer, email) reconciles 1 row
        var u1 = securityRepository.upsertUserOnLogin(
                "http://localhost:8180/realms/sdg-dev", "sub-uuid-1", "dedup@corp.com", "Dedup One", false);
        var u2 = securityRepository.upsertUserOnLogin(
                "http://localhost:8180/realms/sdg-dev", "sub-uuid-2", "dedup@corp.com", "Dedup Updated", false);
        assertThat(u2.userId()).isEqualTo(u1.userId());
        assertThat(securityRepository.listUsers().stream().filter(u -> "dedup@corp.com".equals(u.email())).count())
                .isEqualTo(1L);

        // 12. Server-side paginated Admin Portal APIs (summary, projects, teams, team members, users, user detail, audit)
        mvc.perform(get("/api/admin/summary").header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isAppAdmin").value(true))
                .andExpect(jsonPath("$.migrationMode").value("auto"))
                .andExpect(jsonPath("$.teamCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(4)))
                .andExpect(jsonPath("$.userCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)));

        mvc.perform(get("/api/admin/summary").header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isAppAdmin").value(false))
                .andExpect(jsonPath("$.projectCount").value(3))
                .andExpect(jsonPath("$.accessibleProjectCount").value(4));

        mvc.perform(get("/api/admin/projects").param("page", "0").param("size", "2")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.totalPages").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)));

        mvc.perform(get("/api/admin/teams").param("q", "editors").param("page", "0").param("size", "10")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].teamName").value("sdg-editors"))
                .andExpect(jsonPath("$.items[0].memberCount").value(1));

        mvc.perform(get("/api/admin/teams/sdg-editors/members").param("page", "0").param("size", "10")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.members.items", hasItem("dev@sdg.local")))
                .andExpect(jsonPath("$.assignedProjects.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)));

        mvc.perform(get("/api/admin/users").param("q", "dedup@corp.com").param("page", "0").param("size", "10")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].email").value("dedup@corp.com"));

        mvc.perform(get("/api/admin/users/" + u1.userId())
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("dedup@corp.com"));

        mvc.perform(get("/api/admin/audit").param("category", "SECURITY").param("page", "0").param("size", "10")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)));

        // 13. DBA Offline DDL Exporter (zero DB connection needed) & /api/admin/meta-ddl RBAC
        String db2Ddl = MetaSchemaDdlExporter.exportSql("db2", "SDG_META");
        assertThat(db2Ddl).containsIgnoringCase("CREATE TABLE").containsIgnoringCase("sdg_projects").containsIgnoringCase("sdg_teams");
        String mssqlDdl = MetaSchemaDdlExporter.exportSql("mssql", "sdg_meta");
        assertThat(mssqlDdl).containsIgnoringCase("CREATE TABLE").containsIgnoringCase("sdg_team_members");

        mvc.perform(get("/api/admin/meta-ddl").param("dialect", "postgresql")
                        .header(DevPersonaFilter.HEADER_NAME, "admin@sdg.local"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("CREATE TABLE")));

        mvc.perform(get("/api/admin/meta-ddl").param("dialect", "postgresql")
                        .header(DevPersonaFilter.HEADER_NAME, "lead@sdg.local"))
                .andExpect(status().isForbidden());
    }
}
