package dev.sdg.server.storage;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.CursorPage;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.security.ServerSecretService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FilesystemAndJdbcStoresParityTest {

    @TempDir
    Path tempDir;

    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
    private final DdlSchemaParser ddlParser = new DdlSchemaParser();

    @Test
    void filesystemWorkspaceCrudOptimisticLockingAndRevisionRestore() throws Exception {
        Path fsRoot = tempDir.resolve("fs-ws-crud");
        FilesystemWorkspaceStore store = new FilesystemWorkspaceStore(createFsProps(fsRoot));

        assertThat(store.storageMode()).isEqualTo("filesystem");
        assertThat(store.storageEngineLabel()).isEqualTo("Local Filesystem");
        assertThat(store.exists("proj-a")).isFalse();
        assertThat(store.getVersion("proj-a")).isZero();
        assertThat(store.listRevisions("proj-a")).isEmpty();
        assertThat(store.getRevision("proj-a", 1)).isEmpty();
        assertThatThrownBy(() -> store.readConfigYaml("proj-a")).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> store.exportWorkspaceZip("proj-a", new ByteArrayOutputStream()))
                .isInstanceOf(NoSuchElementException.class);

        Files.createDirectories(fsRoot.resolve("workspaces").resolve(".hidden-meta"));

        String v1Yaml = sampleYaml("proj-a", DialectType.POSTGRESQL, 10L);
        store.createWorkspace("proj-a", v1Yaml);
        assertThat(store.exists("proj-a")).isTrue();
        assertThat(store.getVersion("proj-a")).isEqualTo(1);
        assertThat(store.listWorkspaceNames()).containsExactly("proj-a");
        assertThat(store.readConfigYaml("proj-a")).contains("seed: 10");

        assertThatThrownBy(() -> store.createWorkspace("proj-a", v1Yaml))
                .isInstanceOf(IllegalArgumentException.class);

        String v2Yaml = sampleYaml("proj-a", DialectType.POSTGRESQL, 20L);
        assertThatThrownBy(() -> store.writeConfigYaml("proj-a", v2Yaml, 99, "bad ver", "alice"))
                .isInstanceOf(OptimisticLockException.class)
                .satisfies(ex -> {
                    OptimisticLockException ole = (OptimisticLockException) ex;
                    assertThat(ole.projectName()).isEqualTo("proj-a");
                    assertThat(ole.expectedVersion()).isEqualTo(99);
                    assertThat(ole.currentVersion()).isEqualTo(1);
                });

        assertThat(store.writeConfigYaml("proj-a", v2Yaml, 1, "", "")).isEqualTo(2);
        store.writeConfigYaml("proj-a", sampleYaml("proj-a", DialectType.POSTGRESQL, 30L));
        assertThat(store.getVersion("proj-a")).isEqualTo(3);

        List<ProjectRevision> revs = store.listRevisions("proj-a");
        assertThat(revs).extracting(ProjectRevision::revNo).containsExactly(3, 2, 1);
        assertThat(revs.getFirst().configYaml()).isNull();
        CursorPage<ProjectRevision> revPage = CursorPage.slice(revs, null, 2);
        assertThat(revPage.data()).hasSize(2);
        assertThat(revPage.hasMore()).isTrue();
        assertThat(store.getRevision("proj-a", 1)).isPresent()
                .get().extracting(ProjectRevision::configYaml).asString().contains("seed: 10");

        assertThat(store.restoreRevision("proj-a", 1, "bob")).isEqualTo(4);
        assertThat(store.readConfigYaml("proj-a")).contains("seed: 10");
        assertThatThrownBy(() -> store.restoreRevision("proj-a", 999, "bob"))
                .isInstanceOf(NoSuchElementException.class);

        Path legacyDir = fsRoot.resolve("workspaces").resolve("legacy-proj");
        Files.createDirectories(legacyDir);
        Files.writeString(legacyDir.resolve("sdg-project.yaml"),
                sampleYaml("legacy-proj", DialectType.MYSQL, 1L), StandardCharsets.UTF_8);
        assertThat(store.getVersion("legacy-proj")).isEqualTo(1);
        int legacyV2 = store.writeConfigYaml("legacy-proj", sampleYaml("legacy-proj", DialectType.MYSQL, 2L),
                1, "upgrade", "admin");
        assertThat(legacyV2).isEqualTo(2);
        assertThat(store.listRevisions("legacy-proj")).hasSize(2);
    }

    @Test
    void filesystemWorkspaceFilesSnapshotsCloneRenameAndDelete() throws Exception {
        Path fsRoot = tempDir.resolve("fs-ws-files");
        FilesystemWorkspaceStore store = new FilesystemWorkspaceStore(createFsProps(fsRoot));
        String v1Yaml = sampleYaml("proj-a", DialectType.POSTGRESQL, 10L);
        store.createWorkspace("proj-a", v1Yaml);

        assertThat(store.fileExists("proj-a", "schema.sql")).isFalse();
        assertThat(store.readFile("proj-a", "schema.sql")).isEmpty();
        store.writeFile("proj-a", "schema.sql", "CREATE TABLE users (id INT PRIMARY KEY);");
        store.writeFile("proj-a", "seeds/data.csv", "id,name\n1,Alice\n");
        assertThat(store.fileExists("proj-a", "schema.sql")).isTrue();
        assertThat(store.readFile("proj-a", "schema.sql")).contains("CREATE TABLE users (id INT PRIMARY KEY);");
        assertThatThrownBy(() -> store.writeFile("proj-a", "../../escape.sql", "bad"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.resolveLocalWorkspaceDir("../escape"))
                .isInstanceOf(IllegalArgumentException.class);

        SchemaModel sampleSchema = ddlParser.parse("CREATE TABLE users (id INT PRIMARY KEY, email VARCHAR(80));",
                DialectType.POSTGRESQL);
        store.writeSchemaSnapshot("proj-a", null, sampleSchema);
        assertThat(store.readSchemaSnapshot("proj-a", null)).isPresent()
                .get().extracting(SchemaModel::tableCount).isEqualTo(1);
        store.migrateDefaultSnapshotToPrimary("proj-a");
        assertThat(store.readSchemaSnapshot("proj-a", null)).isEmpty();
        assertThat(store.readSchemaSnapshot("proj-a", "primary")).isPresent();

        store.writeSchemaSnapshot("proj-a", "crm", sampleSchema);
        store.writeFile("proj-a", ".sdg-schemas/broken.json", "{not-valid-json");
        assertThat(store.readSchemaSnapshot("proj-a", "broken")).isEmpty();
        store.deleteSchemaSnapshot("proj-a", "crm");
        assertThat(store.readSchemaSnapshot("proj-a", "crm")).isEmpty();
        store.deleteAllSchemaSnapshots("proj-a");
        assertThat(store.readSchemaSnapshot("proj-a", "primary")).isEmpty();

        store.cloneWorkspace("proj-a", "proj-clone", sampleYaml("proj-clone", DialectType.POSTGRESQL, 10L), "alice");
        assertThat(store.fileExists("proj-clone", "schema.sql")).isTrue();
        assertThat(store.listRevisions("proj-clone")).hasSize(1);
        assertThatThrownBy(() -> store.cloneWorkspace("missing", "x", v1Yaml, "a"))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> store.cloneWorkspace("proj-a", "proj-clone", v1Yaml, "a"))
                .isInstanceOf(IllegalArgumentException.class);

        store.renameWorkspace("proj-clone", "proj-renamed",
                sampleYaml("proj-renamed", DialectType.POSTGRESQL, 10L), "alice");
        assertThat(store.exists("proj-clone")).isFalse();
        assertThat(store.exists("proj-renamed")).isTrue();
        assertThatThrownBy(() -> store.renameWorkspace("missing", "x", v1Yaml, "a"))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> store.renameWorkspace("proj-renamed", "proj-a", v1Yaml, "a"))
                .isInstanceOf(IllegalArgumentException.class);

        store.deleteWorkspace("proj-renamed");
        assertThat(store.exists("proj-renamed")).isFalse();
        store.deleteWorkspace("never-existed");
    }

    @Test
    void filesystemWorkspaceZipExportImportSecurityAndExampleSeeding() throws Exception {
        Path fsRoot = tempDir.resolve("fs-ws-zip");
        FilesystemWorkspaceStore store = new FilesystemWorkspaceStore(createFsProps(fsRoot));
        store.createWorkspace("proj-a", sampleYaml("proj-a", DialectType.POSTGRESQL, 10L));
        store.writeConfigYaml("proj-a", sampleYaml("proj-a", DialectType.POSTGRESQL, 20L));
        store.writeFile("proj-a", "schema.sql", "CREATE TABLE users (id INT PRIMARY KEY);");
        store.writeFile("proj-a", "seeds/data.csv", "id,name\n1,Alice\n");

        ByteArrayOutputStream zipBuf = new ByteArrayOutputStream();
        store.exportWorkspaceZip("proj-a", zipBuf);
        List<String> zipNames = listZipEntries(zipBuf.toByteArray());
        assertThat(zipNames).contains("sdg-project.yaml", "schema.sql", "seeds/data.csv");
        assertThat(zipNames).noneMatch(n -> n.startsWith(".sdg-revisions/"));

        assertThat(store.importWorkspaceZip("proj-imported", new ByteArrayInputStream(zipBuf.toByteArray()))).isTrue();
        assertThat(store.fileExists("proj-imported", "schema.sql")).isTrue();

        assertThat(store.importWorkspaceZip("proj-noyaml",
                new ByteArrayInputStream(buildZip(Map.of("only.sql", "CREATE TABLE t (id INT);"))))).isFalse();
        assertThatThrownBy(() -> store.importWorkspaceZip("proj-slip",
                new ByteArrayInputStream(buildZip(Map.of("../evil.sql", "DROP TABLE x;")))))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> store.importWorkspaceZip("proj-exe",
                new ByteArrayInputStream(buildZip(Map.of("malware.exe", "MZ")))))
                .isInstanceOf(SecurityException.class);

        Path examplesDir = fsRoot.resolve("examples-seed");
        Path ex1 = examplesDir.resolve("orders-sqlserver");
        Files.createDirectories(ex1);
        Files.writeString(ex1.resolve("schema.sql"), "CREATE TABLE t (id INT PRIMARY KEY);", StandardCharsets.UTF_8);
        Path ex2 = examplesDir.resolve("custom-sample");
        Files.createDirectories(ex2);
        Files.writeString(ex2.resolve("sdg-project.yaml"),
                sampleYaml("custom-sample", DialectType.POSTGRESQL, 5L), StandardCharsets.UTF_8);

        store.seedExamplesIfEmpty(examplesDir, configLoader);
        assertThat(store.exists("orders-sqlserver")).isTrue();
        assertThat(store.exists("custom-sample")).isTrue();
        store.seedExamplesIfEmpty(examplesDir, configLoader);
    }

    @Test
    void storageConfigurationRejectsInvalidJdbcSettingsAndSupportsAllMigrationModes() throws Exception {
        Path dbRoot = tempDir.resolve("jdbc-config");
        String h2Url = freshH2PostgresUrl("sdg_cfg");
        String emptyH2Url = freshH2PostgresUrl("sdg_empty");
        StorageConfiguration config = new StorageConfiguration();
        DefaultResourceLoader resourceLoader = new DefaultResourceLoader();

        SdgProperties missingUrlProps = createDbProps(dbRoot, "", "auto");
        FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(missingUrlProps);
        ServerSecretService secrets = new ServerSecretService(missingUrlProps);
        assertThatThrownBy(() -> config.storageBackend(missingUrlProps, artifactStore, artifactStore, secrets, resourceLoader))
                .isInstanceOf(IllegalStateException.class);

        SdgProperties badModeProps = createDbProps(dbRoot, emptyH2Url, "bogus");
        assertThatThrownBy(() -> config.storageBackend(badModeProps, artifactStore, artifactStore, secrets, resourceLoader))
                .isInstanceOf(IllegalArgumentException.class);

        SdgProperties validateEmptyProps = createDbProps(dbRoot, emptyH2Url, "validate");
        assertThatThrownBy(() -> config.storageBackend(validateEmptyProps, artifactStore, artifactStore, secrets, resourceLoader))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Missing or unreadable tables");

        try (StorageConfiguration.StorageBackend backend = config.storageBackend(
                createDbProps(dbRoot, h2Url, "auto"), artifactStore, artifactStore, secrets, resourceLoader)) {
            assertThat(backend.engineLabel()).containsIgnoringCase("H2");

            try (StorageConfiguration.StorageBackend validated = config.storageBackend(
                    createDbProps(dbRoot, h2Url, "validate"), artifactStore, artifactStore, secrets, resourceLoader)) {
                assertThat(validated.workspaceStore().storageMode()).isEqualTo("database");
            }
            try (StorageConfiguration.StorageBackend noneMode = config.storageBackend(
                    createDbProps(dbRoot, h2Url, "none"), artifactStore, artifactStore, secrets, resourceLoader)) {
                assertThat(noneMode.workspaceStore().storageMode()).isEqualTo("database");
            }
        }
    }

    @Test
    void jdbcWorkspaceCrudUpsertOptimisticLockingRevisionsAndFiles() throws Exception {
        Path dbRoot = tempDir.resolve("jdbc-ws-crud");
        try (StorageConfiguration.StorageBackend backend = openLiquibaseBackend(dbRoot, "sdg_ws_crud")) {
            JdbcWorkspaceStore wsStore = (JdbcWorkspaceStore) backend.workspaceStore();

            assertThat(wsStore.storageMode()).isEqualTo("database");
            assertThat(wsStore.storageEngineLabel()).containsIgnoringCase("H2");
            assertThat(wsStore.exists("db-alpha")).isFalse();
            assertThat(wsStore.getVersion("db-alpha")).isZero();
            assertThatThrownBy(() -> wsStore.readConfigYaml("db-alpha")).isInstanceOf(NoSuchElementException.class);

            String alphaV1 = sampleYaml("db-alpha", DialectType.POSTGRESQL, 100L);
            wsStore.createWorkspace("db-alpha", alphaV1);
            assertThat(wsStore.exists("db-alpha")).isTrue();
            assertThat(wsStore.getVersion("db-alpha")).isEqualTo(1);
            assertThat(wsStore.listWorkspaceNames()).contains("db-alpha");
            assertThatThrownBy(() -> wsStore.createWorkspace("db-alpha", alphaV1))
                    .isInstanceOf(IllegalArgumentException.class);

            assertThat(wsStore.writeConfigYaml("db-upsert", ":::not-valid-yaml:::[", null, null, null)).isEqualTo(1);
            assertThat(wsStore.exists("db-upsert")).isTrue();

            String alphaV2 = sampleYaml("db-alpha", DialectType.POSTGRESQL, 200L);
            assertThatThrownBy(() -> wsStore.writeConfigYaml("db-alpha", alphaV2, 5, "stale", "alice"))
                    .isInstanceOf(OptimisticLockException.class);
            assertThat(wsStore.writeConfigYaml("db-alpha", alphaV2, 1, "bump seed", "alice")).isEqualTo(2);

            List<ProjectRevision> dbRevs = wsStore.listRevisions("db-alpha");
            assertThat(dbRevs).extracting(ProjectRevision::revNo).containsExactly(2, 1);
            assertThat(wsStore.getRevision("db-alpha", 1)).isPresent();
            assertThat(wsStore.getRevision("db-alpha", 99)).isEmpty();
            assertThat(wsStore.restoreRevision("db-alpha", 1, "bob")).isEqualTo(3);
            assertThat(wsStore.readConfigYaml("db-alpha")).contains("seed: 100");
            assertThatThrownBy(() -> wsStore.restoreRevision("db-alpha", 99, "bob"))
                    .isInstanceOf(NoSuchElementException.class);

            assertThat(wsStore.fileExists("db-alpha", "schema.sql")).isFalse();
            wsStore.writeFile("db-alpha", "/schema.sql", "CREATE TABLE accounts (id INT PRIMARY KEY);");
            wsStore.writeFile("db-alpha", "schema.sql", "CREATE TABLE accounts (id INT PRIMARY KEY, code VARCHAR(10));");
            wsStore.writeFile("db-alpha", "lookup.csv", "code\nUSD\n");
            wsStore.writeFile("db-alpha", "notes.txt", "readme");
            assertThat(wsStore.fileExists("db-alpha", "schema.sql")).isTrue();
            assertThat(wsStore.readFile("db-alpha", "schema.sql")).get().asString().contains("code VARCHAR(10)");
            assertThatThrownBy(() -> wsStore.readFile("db-alpha", "")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> wsStore.readFile("db-alpha", "../bad.sql")).isInstanceOf(IllegalArgumentException.class);

            Path mirrorDir = wsStore.resolveLocalWorkspaceDir("db-alpha");
            assertThat(Files.isRegularFile(mirrorDir.resolve("sdg-project.yaml"))).isTrue();
            assertThat(Files.isRegularFile(mirrorDir.resolve("schema.sql"))).isTrue();
            assertThatThrownBy(() -> wsStore.resolveLocalWorkspaceDir("../escape"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void jdbcWorkspaceSnapshotsCloneRenameZipSecurityAndExampleMigration() throws Exception {
        Path dbRoot = tempDir.resolve("jdbc-ws-extra");
        try (StorageConfiguration.StorageBackend backend = openLiquibaseBackend(dbRoot, "sdg_ws_extra")) {
            JdbcWorkspaceStore wsStore = (JdbcWorkspaceStore) backend.workspaceStore();
            String alphaV1 = sampleYaml("db-alpha", DialectType.POSTGRESQL, 100L);
            wsStore.createWorkspace("db-alpha", alphaV1);
            wsStore.writeFile("db-alpha", "schema.sql", "CREATE TABLE accounts (id INT PRIMARY KEY, code VARCHAR(10));");
            wsStore.writeFile("db-alpha", "lookup.csv", "code\nUSD\n");

            SchemaModel snapModel = ddlParser.parse("CREATE TABLE accounts (id INT PRIMARY KEY);", DialectType.POSTGRESQL);
            wsStore.writeSchemaSnapshot("db-alpha", null, snapModel);
            assertThat(wsStore.readSchemaSnapshot("db-alpha", null)).isPresent();
            wsStore.migrateDefaultSnapshotToPrimary("db-alpha");
            assertThat(wsStore.readSchemaSnapshot("db-alpha", null)).isEmpty();
            assertThat(wsStore.readSchemaSnapshot("db-alpha", "primary")).isPresent();
            wsStore.writeFile("db-alpha", ".sdg-schemas/bad.json", "{corrupt");
            assertThat(wsStore.readSchemaSnapshot("db-alpha", "bad")).isEmpty();
            wsStore.writeSchemaSnapshot("db-alpha", "secondary", snapModel);
            wsStore.deleteSchemaSnapshot("db-alpha", "secondary");
            assertThat(wsStore.readSchemaSnapshot("db-alpha", "secondary")).isEmpty();
            wsStore.deleteAllSchemaSnapshots("db-alpha");
            assertThat(wsStore.readSchemaSnapshot("db-alpha", "primary")).isEmpty();

            wsStore.writeSchemaSnapshot("db-alpha", "primary", snapModel);
            wsStore.cloneWorkspace("db-alpha", "db-clone", sampleYaml("db-clone", DialectType.POSTGRESQL, 100L), "alice");
            assertThat(wsStore.fileExists("db-clone", "schema.sql")).isTrue();
            assertThat(wsStore.readSchemaSnapshot("db-clone", "primary")).isPresent();
            assertThatThrownBy(() -> wsStore.cloneWorkspace("missing", "x", alphaV1, "a"))
                    .isInstanceOf(NoSuchElementException.class);

            wsStore.renameWorkspace("db-clone", "db-clone", alphaV1, "alice");
            wsStore.renameWorkspace("db-clone", "db-renamed", sampleYaml("db-renamed", DialectType.POSTGRESQL, 100L), "alice");
            assertThat(wsStore.exists("db-clone")).isFalse();
            assertThat(wsStore.exists("db-renamed")).isTrue();
            assertThatThrownBy(() -> wsStore.renameWorkspace("missing", "db-x", alphaV1, "a"))
                    .isInstanceOf(NoSuchElementException.class);
            assertThatThrownBy(() -> wsStore.renameWorkspace("db-renamed", "db-alpha", alphaV1, "a"))
                    .isInstanceOf(IllegalArgumentException.class);

            ByteArrayOutputStream dbZip = new ByteArrayOutputStream();
            wsStore.exportWorkspaceZip("db-alpha", dbZip);
            assertThat(listZipEntries(dbZip.toByteArray())).contains("sdg-project.yaml", "schema.sql", "lookup.csv");

            assertThat(wsStore.importWorkspaceZip("db-imp", new ByteArrayInputStream(dbZip.toByteArray()))).isTrue();
            assertThat(wsStore.fileExists("db-imp", "schema.sql")).isTrue();
            assertThat(wsStore.importWorkspaceZip("db-noyaml",
                    new ByteArrayInputStream(buildZip(Map.of("only.sql", "CREATE TABLE x (id INT);"))))).isFalse();
            assertThatThrownBy(() -> wsStore.importWorkspaceZip("db-slip",
                    new ByteArrayInputStream(buildZip(Map.of("../evil.sql", "x")))))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> wsStore.importWorkspaceZip("db-exe",
                    new ByteArrayInputStream(buildZip(Map.of("bad.exe", "x")))))
                    .isInstanceOf(SecurityException.class);

            Path dbExamples = dbRoot.resolve("examples");
            Path exDir = dbExamples.resolve("sample-sqlserver");
            Files.createDirectories(exDir);
            Files.writeString(exDir.resolve("schema.sql"), "CREATE TABLE t (id INT PRIMARY KEY);", StandardCharsets.UTF_8);
            Files.writeString(exDir.resolve("ignore.bin"), "binary", StandardCharsets.UTF_8);

            Path legacyWs = dbRoot.resolve("workspaces").resolve("migrated-local");
            Files.createDirectories(legacyWs);
            Files.writeString(legacyWs.resolve("sdg-project.yaml"),
                    sampleYaml("migrated-local", DialectType.MYSQL, 7L), StandardCharsets.UTF_8);
            Files.writeString(legacyWs.resolve("schema.sql"), "CREATE TABLE m (id INT);", StandardCharsets.UTF_8);

            wsStore.seedExamplesIfEmpty(dbExamples, configLoader);
            assertThat(wsStore.exists("sample-sqlserver")).isTrue();
            assertThat(wsStore.exists("migrated-local")).isTrue();
            assertThat(wsStore.fileExists("migrated-local", "schema.sql")).isTrue();

            // Mirror sync fingerprints both sdg_projects.version and sdg_project_files[file_path, content_hash],
            // updating on writeFile without a config version bump and pruning deleted files on re-sync.
            Path mirrorDir = wsStore.resolveLocalWorkspaceDir("migrated-local");
            assertThat(Files.readString(mirrorDir.resolve("schema.sql"))).contains("CREATE TABLE m");

            wsStore.writeFile("migrated-local", "schema.sql", "CREATE TABLE m (id INT, note VARCHAR(32));");
            mirrorDir = wsStore.resolveLocalWorkspaceDir("migrated-local");
            assertThat(Files.readString(mirrorDir.resolve("schema.sql"))).contains("note VARCHAR(32)");

            Path staleMarker = mirrorDir.resolve("stale-removed.sql");
            Files.writeString(staleMarker, "stale", StandardCharsets.UTF_8);
            wsStore.writeFile("migrated-local", "extra.csv", "id\n1\n");
            wsStore.resolveLocalWorkspaceDir("migrated-local");
            assertThat(mirrorDir.resolve("extra.csv")).isRegularFile();

            JdbcClient.create(backend.managedDataSource())
                    .sql("DELETE FROM sdg_project_files WHERE project_name = 'migrated-local' AND file_path = 'extra.csv'")
                    .update();
            wsStore.resolveLocalWorkspaceDir("migrated-local");
            assertThat(mirrorDir.resolve("extra.csv")).doesNotExist();
            assertThat(staleMarker).doesNotExist();

            wsStore.deleteWorkspace("db-renamed");
            assertThat(wsStore.exists("db-renamed")).isFalse();
        }
    }

    @Test
    void jdbcRunStoreLifecycleReloadArtifactsCancellationStaleReclamationAndStartupRecovery() throws Exception {
        Path dbRoot = tempDir.resolve("jdbc-runs");
        SdgProperties props = createDbProps(dbRoot, freshH2PostgresUrl("sdg_runs"), "auto");
        FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(props);
        ServerSecretService secrets = new ServerSecretService(props);

        try (StorageConfiguration.StorageBackend backend = new StorageConfiguration().storageBackend(
                props, artifactStore, artifactStore, secrets, new DefaultResourceLoader())) {

            backend.workspaceStore().createWorkspace("db-alpha", sampleYaml("db-alpha", DialectType.POSTGRESQL, 1L));
            backend.workspaceStore().createWorkspace("db-renamed", sampleYaml("db-renamed", DialectType.POSTGRESQL, 2L));
            JdbcRunStore runStore = (JdbcRunStore) backend.runStore();
            JdbcClient jdbc = JdbcClient.create(backend.managedDataSource());

            assertThat(runStore.resolveRunsDir("db-alpha")).isNotNull();

            Path outDir1 = runStore.allocateOutputDir("db-alpha", "run-db-1");
            Files.writeString(outDir1.resolve("users.sql"), "INSERT INTO users VALUES (1);", StandardCharsets.UTF_8);
            Path manifestFile = outDir1.resolve("manifest.json");
            Files.writeString(manifestFile, "{\"tables\":[]}", StandardCharsets.UTF_8);

            RunRecord rec1 = new RunRecord("run-db-1", "db-alpha", List.of(ExportFormat.SQL, ExportFormat.CSV), outDir1);
            rec1.setTriggeredBy("ci-bot");
            rec1.setStatus("RUNNING");
            rec1.rowsEmitted().set(42L);
            rec1.setManifestsByDataSource(Map.of("default", manifestFile, "missing", outDir1.resolve("nope.json")));
            rec1.setQualityReport(new QualityReport("db-alpha", 42L, Instant.now(), 120L, 42L, 350.0, true, List.of()));
            rec1.setPostLoadCounts(Map.of("users", 42L));
            rec1.setBulkLoadReport(BulkLoadReport.fromEntries(
                    BulkLoadMode.JDBC_BATCH,
                    List.of(BulkLoadReport.TableLoadStats.of("users", BulkLoadReport.LOADER_JDBC_BATCH, 42L, 100L, null)),
                    100L
            ));
            runStore.register(rec1);

            runStore.touchHeartbeat("run-db-1", 55L);
            assertThat(runStore.isCancelledExternally("run-db-1")).isFalse();
            assertThat(runStore.isCancelledExternally("run-nonexistent")).isFalse();
            runStore.markCancelling("run-db-1");
            assertThat(runStore.isCancelledExternally("run-db-1")).isTrue();

            Path outDir2 = runStore.allocateOutputDir("db-alpha", "mask-db-2");
            RunRecord rec2 = new RunRecord("mask-db-2", "db-alpha", List.of(ExportFormat.SQL), outDir2);
            rec2.setCopyMaskAudit(new ApiDtos.CopyMaskAudit(
                    10L, 5L, 0L, 25L, 400.0, 2, MaskingConfig.FkHandlingMode.FK_COHERENT,
                    Map.of("users", 10L), List.of("users.email"), List.of(), null
            ));
            runStore.register(rec2);
            runStore.markCancelling("mask-db-2");
            assertThat(runStore.isCancelledExternally("mask-db-2")).isTrue();

            rec1.setStatus("COMPLETED");
            rec1.setFinishedAt(Instant.now());
            List<ApiDtos.ExportedFileInfo> rec1Files = runStore.collectFileDetails(outDir1);
            rec1.setFileDetails(rec1Files);
            rec1.setExportedFiles(rec1Files.stream().map(ApiDtos.ExportedFileInfo::path).toList());
            runStore.persist(rec1);

            RunRecord reloaded1 = runStore.findById("run-db-1").orElseThrow();
            assertThat(reloaded1.status()).isEqualTo("COMPLETED");
            assertThat(reloaded1.qualityReport()).isNotNull();
            assertThat(reloaded1.postLoadCounts()).containsEntry("users", 42L);
            assertThat(reloaded1.bulkLoadReport()).isNotNull();
            assertThat(reloaded1.manifestsByDataSource()).containsOnlyKeys("default");
            assertThat(reloaded1.fileDetails()).isNotEmpty();

            Path outDir3 = runStore.allocateOutputDir("db-renamed", "vend-db-3");
            RunRecord rec3 = new RunRecord("vend-db-3", "db-renamed", List.of(ExportFormat.JSON), outDir3);
            rec3.setStatus("COMPLETED");
            rec3.setFinishedAt(Instant.now());
            runStore.persist(rec3);

            assertThat(runStore.findAll("db-alpha")).hasSize(2);
            assertThat(runStore.findAll(null)).hasSizeGreaterThanOrEqualTo(3);

            assertThat(runStore.resolveArtifact("run-db-1", "users.sql")).isRegularFile();
            try (ArtifactStore.ArtifactStream as = runStore.openArtifact("run-db-1", "users.sql")) {
                assertThat(as.filename()).isEqualTo("users.sql");
                assertThat(as.contentLength()).isGreaterThan(0);
            }
            runStore.publishRunArtifacts(rec1);
            runStore.publishRunArtifacts(null);

            ByteArrayOutputStream runZip = new ByteArrayOutputStream();
            runStore.streamRunZip("run-db-1", runZip);
            assertThat(listZipEntries(runZip.toByteArray())).contains("users.sql");

            assertThatThrownBy(() -> runStore.resolveArtifact("missing-run", "a.sql"))
                    .isInstanceOf(NoSuchElementException.class);
            assertThatThrownBy(() -> runStore.openArtifact("missing-run", "a.sql"))
                    .isInstanceOf(NoSuchElementException.class);
            assertThatThrownBy(() -> runStore.streamRunZip("missing-run", new ByteArrayOutputStream()))
                    .isInstanceOf(NoSuchElementException.class);

            Path outDirStale = runStore.allocateOutputDir("db-alpha", "run-stale-1");
            RunRecord staleRec = new RunRecord("run-stale-1", "db-alpha", List.of(ExportFormat.SQL), outDirStale);
            staleRec.setStatus("RUNNING");
            runStore.register(staleRec);
            jdbc.sql("UPDATE sdg_runs SET heartbeat_at = :old WHERE run_id = 'run-stale-1'")
                    .param("old", Instant.now().minusSeconds(600).toEpochMilli())
                    .update();
            assertThat(runStore.reclaimStaleRuns(Instant.now().minusSeconds(60))).isGreaterThanOrEqualTo(1);

            Path outDirCrash = runStore.allocateOutputDir("db-alpha", "run-crash-1");
            RunRecord crashRec = new RunRecord("run-crash-1", "db-alpha", List.of(ExportFormat.SQL), outDirCrash);
            crashRec.setStatus("RUNNING");
            runStore.register(crashRec);
            JdbcRunStore restartedRunStore = new JdbcRunStore(jdbc, artifactStore);
            assertThat(restartedRunStore.findById("run-crash-1")).isPresent()
                    .get().extracting(RunRecord::status).isEqualTo("INTERRUPTED");

            runStore.deleteForWorkspace(null);
            runStore.deleteForWorkspace("db-renamed");
            assertThat(runStore.findAll("db-renamed")).isEmpty();
        }
    }

    @Test
    void jdbcAuditStoreRecordsListsCountsAndSearchesAcrossCategoriesAndAnsiDialect() throws Exception {
        Path dbRoot = tempDir.resolve("jdbc-audit");
        try (StorageConfiguration.StorageBackend backend = openLiquibaseBackend(dbRoot, "sdg_audit")) {
            JdbcAuditStore auditStore = (JdbcAuditStore) backend.auditStore();
            JdbcClient jdbc = JdbcClient.create(backend.managedDataSource());
            JdbcAuditStore defaultAudit = new JdbcAuditStore(jdbc);
            JdbcAuditStore ansiAudit = new JdbcAuditStore(jdbc, true);

            defaultAudit.record("PROJECT_CREATE", "db-alpha", Map.of("v", 1));
            auditStore.record("u1", "alice@corp.io", "ACCESS_DENIED", "db-alpha", "prod", Map.of("perm", "DELETE"));
            auditStore.record("u2", "bob@corp.io", "MEMBER_ADDED", "db-renamed", null, null);
            auditStore.record("u3", "carol@corp.io", "RUN_GENERATE_COMPLETED", "db-alpha", null, Map.of("rows", 10));

            assertThat(auditStore.listRecent("db-alpha", 10)).hasSize(3);
            assertThat(ansiAudit.listRecent(null, 10)).hasSize(4);
            assertThat(auditStore.countEvents(null)).isEqualTo(4L);
            assertThat(auditStore.countEvents(Set.of())).isZero();
            assertThat(auditStore.countEvents(Set.of("db-alpha"))).isEqualTo(3L);

            assertThat(auditStore.searchPage(Set.of(), "", "ALL", 0, 10).items()).isEmpty();
            assertThat(auditStore.searchPage(Set.of("db-alpha"), "alice", "SECURITY", 0, 10).items()).hasSize(1);
            assertThat(auditStore.searchPage(null, "bob", "RBAC", 0, 10).items()).hasSize(1);
            assertThat(ansiAudit.searchPage(Set.of("db-alpha"), null, "PROJECT", 0, 10).items()).hasSize(2);
            assertThat(auditStore.searchPage(null, "nomatch-xyz", "ALL", 0, 10).totalElements()).isZero();
        }
    }

    @Test
    void jdbcIdempotencyAndDistributedLockStoresEnforceExclusivityAndPurge() throws Exception {
        Path dbRoot = tempDir.resolve("jdbc-idem-lock");
        try (StorageConfiguration.StorageBackend backend = openLiquibaseBackend(dbRoot, "sdg_idem_lock")) {
            JdbcIdempotencyStore idemStore = (JdbcIdempotencyStore) backend.idempotencyStore();
            JdbcDistributedLockStore lockStore = (JdbcDistributedLockStore) backend.distributedLockStore();

            idemStore.save("gen:db-alpha", "key-1", "hash-a", 200, "{\"ok\":true}", Duration.ofMinutes(5));
            idemStore.save("gen:db-alpha", "key-1", "hash-a", 200, "{\"ok\":true}", Duration.ofMinutes(5));
            idemStore.save("gen:db-alpha", "  ", "hash-x", 200, "{}", Duration.ofMinutes(5));
            assertThat(idemStore.find("gen:db-alpha", "key-1")).isPresent();
            assertThat(idemStore.find("gen:db-alpha", null)).isEmpty();
            assertThat(idemStore.purgeExpired(Instant.now().plus(Duration.ofHours(1)))).isGreaterThanOrEqualTo(1);

            String longKey = "lock-" + "x".repeat(150);
            assertThat(lockStore.tryAcquire(longKey, "owner-1", Duration.ofSeconds(30))).isTrue();
            assertThat(lockStore.tryAcquire(longKey, "owner-2", Duration.ofSeconds(30))).isFalse();
            lockStore.release(longKey, "owner-2");
            assertThat(lockStore.tryAcquire(longKey, "owner-2", Duration.ofSeconds(30))).isFalse();
            lockStore.release(longKey, "owner-1");
            assertThat(lockStore.tryAcquire(longKey, "owner-2", Duration.ofSeconds(30))).isTrue();
            lockStore.release(longKey, "owner-2");
        }
    }

    @Test
    void filesystemArtifactStoreValidatesPathsAndCategorizesAllExtensions() throws Exception {
        Path fsRoot = tempDir.resolve("fs-artifacts");
        FilesystemArtifactStore artifacts = new FilesystemArtifactStore(createFsProps(fsRoot));

        assertThat(artifacts.isHealthy()).isTrue();
        assertThat(artifacts.backendLabel()).contains("Local Filesystem");
        assertThatThrownBy(() -> artifacts.allocateOutputDir("../bad", "r1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> artifacts.resolveRunsDir("../bad"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> artifacts.streamDirectoryZip(fsRoot.resolve("nonexistent"), new ByteArrayOutputStream()))
                .isInstanceOf(NoSuchElementException.class);
        assertThat(artifacts.collectFileDetails(null)).isEmpty();
        assertThat(artifacts.collectFileDetails(fsRoot.resolve("missing"))).isEmpty();

        assertThat(ArtifactStore.categorize("quality-report.json")).isEqualTo("REPORT");
        assertThat(ArtifactStore.categorize("bulk-loaders/load.sh")).isEqualTo("BULK_SCRIPT");
        assertThat(ArtifactStore.categorize("loader.ctl")).isEqualTo("BULK_SCRIPT");
        assertThat(ArtifactStore.categorize("01_users.sql")).isEqualTo("SQL");
        assertThat(ArtifactStore.categorize("users.csv")).isEqualTo("CSV");
        assertThat(ArtifactStore.categorize("users.ndjson")).isEqualTo("NDJSON");
        assertThat(ArtifactStore.categorize("users.json")).isEqualTo("JSON");
        assertThat(ArtifactStore.categorize("users.parquet")).isEqualTo("PARQUET");
        assertThat(ArtifactStore.categorize("readme.txt")).isEqualTo("OTHER");
        assertThat(ArtifactStore.categorize(null)).isEqualTo("OTHER");
    }

    @Test
    void filesystemRunStorePersistsReloadsRecoversInFlightAndSupportsInterfaceDefaults() throws Exception {
        Path fsRoot = tempDir.resolve("fs-runs");
        FilesystemArtifactStore artifacts = new FilesystemArtifactStore(createFsProps(fsRoot));
        FilesystemRunStore runStore = new FilesystemRunStore(artifacts);

        Path dirDone = runStore.allocateOutputDir("ws-1", "run-done");
        Files.writeString(dirDone.resolve("out.sql"), "SELECT 1;", StandardCharsets.UTF_8);
        Path manifest = dirDone.resolve("m.json");
        Files.writeString(manifest, "{}", StandardCharsets.UTF_8);

        RunRecord done = new RunRecord("run-done", "ws-1", List.of(ExportFormat.SQL), dirDone);
        done.setTriggeredBy(null);
        assertThat(done.triggeredBy()).isEqualTo("local-user");
        done.setTriggeredBy("x".repeat(200));
        assertThat(done.triggeredBy()).hasSize(128);
        done.setStatus("COMPLETED");
        done.setFinishedAt(Instant.now());
        done.rowsEmitted().set(15L);
        done.setManifestsByDataSource(Map.of("default", manifest, "gone", dirDone.resolve("gone.json")));
        done.setPostLoadCounts(Map.of("t", 15L));
        runStore.persist(done);
        runStore.publishRunArtifacts(done);
        runStore.publishRunArtifacts(null);

        Path dirInFlight = runStore.allocateOutputDir("ws-1", "run-inflight");
        RunRecord inFlight = new RunRecord("run-inflight", "ws-1", List.of(ExportFormat.CSV), dirInFlight);
        inFlight.setStatus("RUNNING");
        assertThat(inFlight.isTerminal()).isFalse();
        runStore.persist(inFlight);

        Path dirPendingAppr = runStore.allocateOutputDir("ws-1", "run-appr-pending");
        RunRecord pendingAppr = new RunRecord("run-appr-pending", "ws-1", List.of(ExportFormat.SQL), dirPendingAppr);
        pendingAppr.setStatus("APPROVAL_PENDING");
        pendingAppr.setApprovalRequired(true);
        pendingAppr.setApprovalReason("Prod gate");
        pendingAppr.setRequestedByUserId("u-req");
        pendingAppr.setDeferredRequestJson("{\"kind\":\"GENERATE\"}");
        runStore.register(pendingAppr);

        Path dirCorrupt = runStore.allocateOutputDir("ws-1", "run-corrupt");
        Files.writeString(dirCorrupt.resolve(".sdg-run-meta.json"), "{corrupt-json", StandardCharsets.UTF_8);

        FilesystemRunStore reloadedStore = new FilesystemRunStore(artifacts);
        assertThat(reloadedStore.findById("run-done")).isPresent()
                .get().satisfies(r -> {
                    assertThat(r.status()).isEqualTo("COMPLETED");
                    assertThat(r.manifestsByDataSource()).containsOnlyKeys("default");
                    assertThat(r.fileDetails()).isNotEmpty();
                });
        assertThat(reloadedStore.findById("run-inflight")).isPresent()
                .get().extracting(RunRecord::status).isEqualTo("INTERRUPTED");
        assertThat(reloadedStore.findById("run-appr-pending")).isPresent()
                .get().satisfies(r -> {
                    assertThat(r.status()).isEqualTo("APPROVAL_PENDING");
                    assertThat(r.approvalRequired()).isTrue();
                    assertThat(r.approvalReason()).isEqualTo("Prod gate");
                    assertThat(r.requestedByUserId()).isEqualTo("u-req");
                    assertThat(r.deferredRequestJson()).isEqualTo("{\"kind\":\"GENERATE\"}");
                });
        assertThat(reloadedStore.findById("run-corrupt")).isEmpty();

        assertThat(reloadedStore.resolveArtifact("run-done", "out.sql")).isRegularFile();
        try (ArtifactStore.ArtifactStream as = reloadedStore.openArtifact("run-done", "out.sql")) {
            assertThat(as.contentLength()).isEqualTo(9L);
        }
        ByteArrayOutputStream runZip = new ByteArrayOutputStream();
        reloadedStore.streamRunZip("run-done", runZip);
        assertThat(listZipEntries(runZip.toByteArray())).contains("out.sql");

        assertThatThrownBy(() -> reloadedStore.resolveArtifact("missing", "out.sql"))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> reloadedStore.openArtifact("missing", "out.sql"))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> reloadedStore.streamRunZip("missing", new ByteArrayOutputStream()))
                .isInstanceOf(NoSuchElementException.class);

        reloadedStore.touchHeartbeat("run-done", 15L);
        reloadedStore.markCancelling("run-done");
        assertThat(reloadedStore.isCancelledExternally("run-done")).isFalse();
        assertThat(reloadedStore.reclaimStaleRuns(Instant.now())).isZero();

        RunStore minimalRunStore = new RunStore() {
            @Override public void register(RunRecord record) {}
            @Override public void persist(RunRecord record) {}
            @Override public Optional<RunRecord> findById(String runId) { return Optional.empty(); }
            @Override public List<RunRecord> findAll(String workspaceFilter) { return List.of(); }
            @Override public void deleteForWorkspace(String workspaceName) {}
            @Override public Path allocateOutputDir(String safeWorkspace, String runId) { return dirDone; }
            @Override public Path resolveRunsDir(String safeWorkspace) { return dirDone; }
            @Override public Path resolveArtifact(String runId, String relativeFile) { return dirDone.resolve(relativeFile); }
            @Override public void streamRunZip(String runId, OutputStream out) {}
            @Override public List<ApiDtos.ExportedFileInfo> collectFileDetails(Path outputDir) { return List.of(); }
        };
        try (ArtifactStore.ArtifactStream defStream = minimalRunStore.openArtifact("run-done", "out.sql")) {
            assertThat(defStream.filename()).isEqualTo("out.sql");
        }
        minimalRunStore.publishRunArtifacts(done);

        reloadedStore.deleteForWorkspace(null);
        reloadedStore.deleteForWorkspace("ws-1");
        assertThat(reloadedStore.findAll("ws-1")).isEmpty();
    }

    @Test
    void filesystemIdempotencyStorePersistsReloadsAndPurgesExpiredEntries() throws Exception {
        Path fsRoot = tempDir.resolve("fs-idem");
        FilesystemArtifactStore artifacts = new FilesystemArtifactStore(createFsProps(fsRoot));
        FilesystemIdempotencyStore fsIdem = new FilesystemIdempotencyStore(artifacts);

        fsIdem.save("scope-a", "k1", "h1", 200, "{\"a\":1}", Duration.ofMinutes(10));
        fsIdem.save("scope-a", "k1", "h2", 200, "{\"a\":2}", Duration.ofMinutes(10));
        fsIdem.save("scope-a", "   ", "h3", 200, "{}", Duration.ofMinutes(10));
        assertThat(fsIdem.find("scope-a", "k1")).isPresent()
                .get().extracting(IdempotencyStore.StoredResponse::requestHash).isEqualTo("h1");
        assertThat(fsIdem.find("scope-a", null)).isEmpty();
        assertThat(fsIdem.find("scope-a", "missing")).isEmpty();

        FilesystemIdempotencyStore reloadedIdem = new FilesystemIdempotencyStore(artifacts);
        assertThat(reloadedIdem.find("scope-a", "k1")).isPresent();
        assertThat(reloadedIdem.purgeExpired(Instant.now().plus(Duration.ofHours(1)))).isEqualTo(1);
        assertThat(reloadedIdem.purgeExpired(Instant.now())).isZero();
    }

    @Test
    void loggingAuditInMemoryLocksPageResponseAndContentHashingCoverEdgeCases() {
        LoggingAuditStore logAudit = new LoggingAuditStore();
        logAudit.record("PROJECT_CREATE", "p1", Map.of("k", "v"));
        logAudit.record("u1", "alice@corp.io", "ACCESS_DENIED", "p1", "prod", null);
        logAudit.record("u2", null, "TEAM_UPDATED", "p2", null, Map.of());
        logAudit.record("u3", "carol@corp.io", "RUN_COPY_MASK_COMPLETED", "p1", null, Map.of());
        logAudit.record("u4", "dave@corp.io", "OTHER_EVENT", "p2", null, Map.of());

        assertThat(logAudit.listRecent("p1", 10)).hasSize(3);
        assertThat(logAudit.listRecent(null, 10)).hasSize(5);
        assertThat(logAudit.countEvents(null)).isEqualTo(5L);
        assertThat(logAudit.countEvents(Set.of("p1"))).isEqualTo(3L);

        assertThat(logAudit.searchPage(Set.of("p1"), "alice", "SECURITY", 0, 10).items()).hasSize(1);
        assertThat(logAudit.searchPage(null, "team", "RBAC", 0, 10).items()).hasSize(1);
        assertThat(logAudit.searchPage(Set.of("p1"), null, "PROJECT", 0, 10).items()).hasSize(2);
        assertThat(logAudit.searchPage(null, "p2", "CUSTOM_CAT", 0, 10).items()).hasSize(2);
        assertThat(logAudit.searchPage(null, "no-match", "ALL", 0, 10).items()).isEmpty();

        InMemoryDistributedLockStore memLock = new InMemoryDistributedLockStore();
        assertThat(memLock.tryAcquire("k", "owner1", Duration.ofSeconds(30))).isTrue();
        assertThat(memLock.tryAcquire("k", "owner1", Duration.ofSeconds(30))).isTrue();
        assertThat(memLock.tryAcquire("k", "owner2", Duration.ofSeconds(30))).isFalse();
        memLock.release("k", "owner2");
        assertThat(memLock.tryAcquire("k", "owner2", Duration.ofSeconds(30))).isFalse();
        memLock.release("k", "owner1");
        assertThat(memLock.tryAcquire("k", "owner2", Duration.ofSeconds(30))).isTrue();

        assertThat(PageResponse.sqlLimitOffsetClause(true)).contains("FETCH NEXT");
        assertThat(PageResponse.sqlLimitOffsetClause(false)).contains("LIMIT :limit");
        assertThat(PageResponse.sliceList(List.of(), 0, 10).totalPages()).isEqualTo(1);
        assertThat(PageResponse.sliceList(List.of("a", "b", "c"), 1, 2).items()).containsExactly("c");
        assertThat(ContentHashing.sha256Hex(null)).hasSize(64);
        assertThat(ContentHashing.sha256Hex("hello")).hasSize(64);
    }

    @Test
    void jdbcRunStoreEliminatesNPlusOneListCallsPersistsExportedFilesAndSupportsBoundedRanges() throws Exception {
        Path dbRoot = tempDir.resolve("jdbc-nplus1");
        SdgProperties props = createDbProps(dbRoot, freshH2PostgresUrl("sdg_nplus1"), "auto");
        var listCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        FilesystemArtifactStore countingArtifactStore = new FilesystemArtifactStore(props) {
            @Override
            public List<ApiDtos.ExportedFileInfo> listRunArtifacts(String safeWorkspace, String runId, Path runOutputDir)
                    throws IOException {
                listCalls.incrementAndGet();
                if ("run-legacy-with-files".equals(runId)) {
                    return List.of(new ApiDtos.ExportedFileInfo("orders.sql", "SQL", 128L));
                }
                return super.listRunArtifacts(safeWorkspace, runId, runOutputDir);
            }
        };
        ServerSecretService secrets = new ServerSecretService(props);

        try (StorageConfiguration.StorageBackend backend = new StorageConfiguration().storageBackend(
                props, countingArtifactStore, countingArtifactStore, secrets, new DefaultResourceLoader())) {
            JdbcClient jdbc = JdbcClient.create(backend.managedDataSource());
            JdbcRunStore store = new JdbcRunStore(jdbc, countingArtifactStore, 120, false);

            // 1. Terminal run with fileDetails persists JSON array; reload makes 0 listRunArtifacts calls
            Path dirWithFiles = store.allocateOutputDir("ws-a", "run-with-files");
            Files.writeString(dirWithFiles.resolve("users.sql"), "0123456789ABCDEF", StandardCharsets.UTF_8);
            RunRecord rWithFiles = new RunRecord("run-with-files", "ws-a", List.of(ExportFormat.SQL),
                    dirWithFiles, Instant.now().minusSeconds(30));
            rWithFiles.setStatus("COMPLETED");
            rWithFiles.setFinishedAt(Instant.now());
            rWithFiles.setFileDetails(List.of(new ApiDtos.ExportedFileInfo("users.sql", "SQL", 16L)));
            rWithFiles.setExportedFiles(List.of("users.sql"));
            store.persist(rWithFiles);

            // 2. Terminal run with empty fileDetails persists "[]" (not NULL)
            Path dirEmpty = store.allocateOutputDir("ws-a", "run-empty-term");
            RunRecord rEmptyTerm = new RunRecord("run-empty-term", "ws-a", List.of(ExportFormat.JDBC),
                    dirEmpty, Instant.now().minusSeconds(20));
            rEmptyTerm.setStatus("COMPLETED");
            rEmptyTerm.setFinishedAt(Instant.now());
            store.persist(rEmptyTerm);
            String emptyJson = jdbc.sql("SELECT exported_files_json FROM sdg_runs WHERE run_id = 'run-empty-term'")
                    .query(String.class).single();
            assertThat(emptyJson).isEqualTo("[]");

            // 3. In-flight run keeps exported_files_json NULL
            Path dirRunning = store.allocateOutputDir("ws-b", "run-inflight-null");
            RunRecord rRunning = new RunRecord("run-inflight-null", "ws-b", List.of(ExportFormat.SQL),
                    dirRunning, Instant.now().minusSeconds(10));
            rRunning.setStatus("RUNNING");
            store.register(rRunning);
            long inflightNullCount = jdbc.sql(
                    "SELECT COUNT(*) FROM sdg_runs WHERE run_id = 'run-inflight-null' AND exported_files_json IS NULL")
                    .query(Long.class).single();
            assertThat(inflightNullCount).isEqualTo(1L);

            // 4. Legacy rows (exported_files_json IS NULL) with non-existent local dirs
            long tLegacy = Instant.now().minusSeconds(40).toEpochMilli();
            jdbc.sql("""
                    INSERT INTO sdg_runs (run_id, project_name, run_kind, run_status, started_at, finished_at,
                                          formats_json, rows_emitted, output_dir)
                    VALUES ('run-legacy-with-files', 'ws-b', 'GENERATE', 'COMPLETED', :t, :t, '["SQL"]', 10, :dir)
                    """).param("t", tLegacy).param("dir", dbRoot.resolve("missing-1").toString()).update();
            jdbc.sql("""
                    INSERT INTO sdg_runs (run_id, project_name, run_kind, run_status, started_at, finished_at,
                                          formats_json, rows_emitted, output_dir)
                    VALUES ('run-legacy-empty', 'ws-b', 'GENERATE', 'FAILED', :t, :t, '["JDBC"]', 0, :dir)
                    """).param("t", tLegacy - 1000).param("dir", dbRoot.resolve("missing-2").toString()).update();

            // findAll / findPage make ZERO listRunArtifacts calls even with NULL legacy rows
            JdbcRunStore coldReader = new JdbcRunStore(jdbc, countingArtifactStore, 120, false);
            listCalls.set(0);
            List<RunRecord> all = coldReader.findAll(null);
            assertThat(all).hasSize(5);
            assertThat(coldReader.findPage("ws-a", 0, 1)).hasSize(1);
            assertThat(listCalls.get()).isZero();

            // Pagination & counts
            assertThat(coldReader.countRuns(null)).isEqualTo(5);
            assertThat(coldReader.countRuns("ws-a")).isEqualTo(2);
            assertThat(coldReader.countRunsByWorkspace()).containsEntry("ws-a", 2).containsEntry("ws-b", 3);
            assertThat(coldReader.findPage(null, 0, 0)).isEmpty();

            // findById backfills legacy rows once and persists JSON / "[]"
            RunRecord legacyLoaded = coldReader.findById("run-legacy-with-files").orElseThrow();
            assertThat(legacyLoaded.exportedFiles()).containsExactly("orders.sql");
            assertThat(listCalls.get()).isEqualTo(1);
            assertThat(coldReader.findById("run-legacy-with-files").orElseThrow().exportedFiles())
                    .containsExactly("orders.sql");
            assertThat(listCalls.get()).isEqualTo(1);

            RunRecord legacyEmpty = coldReader.findById("run-legacy-empty").orElseThrow();
            assertThat(legacyEmpty.fileDetails()).isEmpty();
            assertThat(listCalls.get()).isEqualTo(2);
            assertThat(jdbc.sql("SELECT exported_files_json FROM sdg_runs WHERE run_id = 'run-legacy-empty'")
                    .query(String.class).single()).isEqualTo("[]");
            coldReader.findById("run-legacy-empty");
            assertThat(listCalls.get()).isEqualTo(2);

            // Terminal run with persisted "[]" never triggers listRunArtifacts
            assertThat(coldReader.findById("run-empty-term").orElseThrow().fileDetails()).isEmpty();
            assertThat(listCalls.get()).isEqualTo(2);

            // Bounded Range reads on local RunStore / ArtifactStore
            try (ArtifactStore.ArtifactStream slice = store.openArtifactRange("run-with-files", "users.sql", 4L, 9L)) {
                assertThat(slice.contentLength()).isEqualTo(6L);
                assertThat(slice.totalLength()).isEqualTo(16L);
                assertThat(new String(slice.inputStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("456789");
            }
            try (ArtifactStore.ArtifactStream past = store.openArtifactRange("run-with-files", "users.sql", 100L, 200L)) {
                assertThat(past.contentLength()).isZero();
                assertThat(past.totalLength()).isEqualTo(16L);
                assertThat(past.inputStream().readAllBytes()).isEmpty();
            }
            assertThatThrownBy(() -> store.openArtifactRange("run-with-files", "users.sql", -1L, 4L))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private StorageConfiguration.StorageBackend openLiquibaseBackend(Path dbRoot, String prefix) throws Exception {
        SdgProperties props = createDbProps(dbRoot, freshH2PostgresUrl(prefix), "auto");
        FilesystemArtifactStore artifacts = new FilesystemArtifactStore(props);
        ServerSecretService secrets = new ServerSecretService(props);
        return new StorageConfiguration().storageBackend(
                props, artifacts, artifacts, secrets, new DefaultResourceLoader());
    }

    private static String freshH2PostgresUrl(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }

    private String sampleYaml(String name, DialectType dialect, long seed) {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName(name);
        cfg.setDialect(dialect);
        cfg.setSeed(seed);
        cfg.setDefaultRows(5);
        return configLoader.toYaml(cfg);
    }

    private static SdgProperties createFsProps(Path root) {
        return new SdgProperties(
                "SDG Studio",
                root.resolve("workspaces").toString(),
                root.resolve("drivers").toString(),
                root.resolve("output").toString(),
                root.resolve("runs").toString(),
                root.resolve("examples").toString(),
                true, true, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null), null
        );
    }

    private static SdgProperties createDbProps(Path root, String jdbcUrl, String migrationMode) {
        return new SdgProperties(
                "SDG Studio",
                root.resolve("workspaces").toString(),
                root.resolve("drivers").toString(),
                root.resolve("output").toString(),
                root.resolve("runs").toString(),
                root.resolve("examples").toString(),
                true, true, false, true, List.of(), 4, 120, "database",
                new SdgProperties.MetaDbProperties(jdbcUrl, "sa", "", "", "", migrationMode, 5),
                new SdgProperties.AuthProperties("none", null), null
        );
    }

    private static byte[] buildZip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static List<String> listZipEntries(byte[] zipBytes) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                names.add(e.getName());
            }
        }
        return names;
    }
}
