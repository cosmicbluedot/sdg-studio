package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.plugin.PluginRegistry;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.core.security.MerkleTreeDigest;
import dev.sdg.core.stats.KllSketch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.security.Signature;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class V011CliFeaturesTest {

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    private static final String DDL = """
            CREATE TABLE customers (
                id INT PRIMARY KEY,
                email VARCHAR(120) NOT NULL UNIQUE,
                full_name VARCHAR(80) NOT NULL
            );
            CREATE TABLE orders (
                order_id INT PRIMARY KEY,
                customer_id INT NOT NULL REFERENCES customers(id),
                amount DECIMAL(10, 2) NOT NULL
            );
            """;

    @Test
    void loadsPluginsDirAndCustomPluginFormatAndBlocksNativeImageRuntime(@TempDir Path tempDir) throws Exception {
        Path pluginsDir = tempDir.resolve("plugins");
        Files.createDirectories(pluginsDir);
        buildPluginSinkJar(tempDir.resolve("plugin-build"), pluginsDir.resolve("test-sink.jar"));

        Path ws = Files.createDirectories(tempDir.resolve("ws"));
        Files.writeString(ws.resolve("schema.sql"), DDL, StandardCharsets.UTF_8);
        Path proj = ws.resolve("sdg-project.yaml");
        Files.writeString(proj, """
                name: plugin-proj
                dialect: POSTGRESQL
                seed: 2026
                ddlFiles:
                  - schema.sql
                tables:
                  customers:
                    rows: 4
                  orders:
                    rows: 6
                """, StandardCharsets.UTF_8);

        Path outDir = tempDir.resolve("out");
        try {
            ExecResult res = execCli(
                    "--plugins-dir", pluginsDir.toString(),
                    "generate",
                    "-p", proj.toString(),
                    "-f", "DELTA,CDC_DEBEZIUM,DOCUMENT_NDJSON,ELASTICSEARCH_BULK",
                    "--plugin-format", "CUSTOM_NDJSON",
                    "--warehouse-ddl", "SNOWFLAKE,BIGQUERY,DATABRICKS,REDSHIFT",
                    "--warehouse-stage", "MY_STAGE",
                    "--warehouse-uri-prefix", "s3://sdg-bucket/prefix",
                    "--warehouse-iam-role", "arn:aws:iam::123456789012:role/sdg",
                    "-o", outDir.toString()
            );
            assertThat(res.exitCode()).as("stderr=%s", res.stderr()).isZero();

            assertThat(Files.exists(outDir.resolve("custom-rows.txt"))).isTrue();
            assertThat(Files.readAllLines(outDir.resolve("custom-rows.txt"))).hasSize(10);
            assertThat(Files.exists(outDir.resolve("delta/public.customers/_delta_log/00000000000000000000.json"))).isTrue();
            assertThat(Files.exists(outDir.resolve("debezium-cdc/sdg.public.customers.ndjson"))).isTrue();
            assertThat(Files.exists(outDir.resolve("documents/public.customers.ndjson"))).isTrue();
            assertThat(Files.exists(outDir.resolve("elasticsearch/public.customers.bulk.ndjson"))).isTrue();
            assertThat(Files.exists(outDir.resolve("elasticsearch/public.customers.mapping.json"))).isTrue();
            assertThat(Files.exists(outDir.resolve("warehouse-ddl/load-snowflake.sql"))).isTrue();
            assertThat(Files.exists(outDir.resolve("warehouse-ddl/load-bigquery.sql"))).isTrue();
            assertThat(Files.exists(outDir.resolve("warehouse-ddl/load-databricks.sql"))).isTrue();
            assertThat(Files.exists(outDir.resolve("warehouse-ddl/load-redshift.sql"))).isTrue();

            String prev = System.getProperty("org.graalvm.nativeimage.imagecode");
            try {
                System.setProperty("org.graalvm.nativeimage.imagecode", "runtime");
                ExecResult nativeBlocked = execCli(
                        "--plugins-dir", pluginsDir.toString(),
                        "doctor"
                );
                assertThat(nativeBlocked.exitCode()).isNotZero();
                assertThat(nativeBlocked.stderr()).contains("native-image");
            } finally {
                if (prev == null) System.clearProperty("org.graalvm.nativeimage.imagecode");
                else System.setProperty("org.graalvm.nativeimage.imagecode", prev);
            }
        } finally {
            PluginRegistry.closeAll();
        }
    }

    @Test
    void ingestsDbtFlywayLiquibaseSchemasAndTierADialects(@TempDir Path tempDir) throws Exception {
        // 1. dbt manifest.json
        Path dbtManifest = tempDir.resolve("manifest.json");
        Files.writeString(dbtManifest, """
                {
                  "metadata": { "dbt_schema_version": "https://schemas.getdbt.com/dbt/manifest/v11.json" },
                  "nodes": {
                    "model.demo.users": {
                      "resource_type": "model",
                      "schema": "analytics",
                      "name": "users",
                      "columns": {
                        "id": { "name": "id", "data_type": "BIGINT" },
                        "email": { "name": "email", "data_type": "VARCHAR(120)" }
                      }
                    }
                  },
                  "sources": {}
                }
                """, StandardCharsets.UTF_8);
        ExecResult dbtInspect = execCli("--json", "inspect", "-d", dbtManifest.toString(), "--dialect", "DUCKDB");
        assertThat(dbtInspect.exitCode()).as("stderr=%s", dbtInspect.stderr()).isZero();
        JsonNode dbtJson = CliContext.JSON.readTree(dbtInspect.stdout());
        assertThat(dbtJson.get("dialect").asString()).isEqualTo("DUCKDB");
        assertThat(dbtJson.get("tableCount").asInt()).isEqualTo(1);

        // 2. Flyway directory
        Path flywayDir = Files.createDirectories(tempDir.resolve("flyway"));
        Files.writeString(flywayDir.resolve("V1__init.sql"),
                "CREATE TABLE accounts (id INT PRIMARY KEY, code VARCHAR(20) NOT NULL);", StandardCharsets.UTF_8);
        Files.writeString(flywayDir.resolve("V2__add_col.sql"),
                "ALTER TABLE accounts ADD COLUMN status VARCHAR(16);", StandardCharsets.UTF_8);
        ExecResult fwInspect = execCli("--json", "inspect", "-d", flywayDir.toString(), "--dialect", "COCKROACHDB");
        assertThat(fwInspect.exitCode()).isZero();
        assertThat(CliContext.JSON.readTree(fwInspect.stdout()).get("dialect").asString()).isEqualTo("COCKROACHDB");

        // 3. Liquibase XML changelog
        Path lbXml = tempDir.resolve("db.changelog.xml");
        Files.writeString(lbXml, """
                <?xml version="1.0" encoding="UTF-8"?>
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog">
                  <changeSet id="1" author="sdg">
                    <createTable tableName="ledgers">
                      <column name="id" type="BIGINT"><constraints primaryKey="true" nullable="false"/></column>
                      <column name="currency" type="CHAR(3)"/>
                    </createTable>
                  </changeSet>
                </databaseChangeLog>
                """, StandardCharsets.UTF_8);
        ExecResult lbInspect = execCli("--json", "inspect", "-d", lbXml.toString(), "--dialect", "MARIADB");
        assertThat(lbInspect.exitCode()).isZero();
        assertThat(CliContext.JSON.readTree(lbInspect.stdout()).get("dialect").asString()).isEqualTo("MARIADB");

        // 4. init with Tier-A dialect
        Path initDir = tempDir.resolve("init-ch");
        ExecResult initRes = execCli("--json", "init", initDir.toString(), "-n", "ch_demo", "--dialect", "CLICKHOUSE");
        assertThat(initRes.exitCode()).isZero();
        assertThat(CliContext.JSON.readTree(initRes.stdout()).get("dialect").asString()).isEqualTo("CLICKHOUSE");
    }

    @Test
    void copyMaskSharesExactFpeMaskedStreamAcrossJdbcDeltaCdcAndDocuments(@TempDir Path tempDir) throws Exception {
        String bridgePrefix = "jdbc:postgresql://127.0.0.1:5432/h2v11_";
        Driver bridgeDriver = new Driver() {
            @Override public boolean acceptsURL(String url) { return url != null && url.startsWith(bridgePrefix); }
            @Override public Connection connect(String url, Properties info) throws SQLException {
                if (!acceptsURL(url)) return null;
                String name = url.substring(bridgePrefix.length());
                int q = name.indexOf('?');
                if (q >= 0) name = name.substring(0, q);
                return DriverManager.getConnection("jdbc:h2:mem:h2v11_" + name + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
            }
            @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) { return new DriverPropertyInfo[0]; }
            @Override public int getMajorVersion() { return 1; }
            @Override public int getMinorVersion() { return 0; }
            @Override public boolean jdbcCompliant() { return false; }
            @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        };
        DriverManager.registerDriver(bridgeDriver);

        String srcUrl = bridgePrefix + "src_" + System.nanoTime();
        String tgtUrl = bridgePrefix + "tgt_" + System.nanoTime();

        try (Connection src = DriverManager.getConnection(srcUrl, "sa", "");
             Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement sSt = src.createStatement();
             Statement tSt = tgt.createStatement()) {
            sSt.execute("CREATE TABLE customers (id INT PRIMARY KEY, email VARCHAR(120) NOT NULL, full_name VARCHAR(80) NOT NULL)");
            sSt.execute("CREATE TABLE orders (order_id INT PRIMARY KEY, customer_id INT NOT NULL REFERENCES customers(id), amount DECIMAL(10,2) NOT NULL)");
            sSt.execute("INSERT INTO customers VALUES (1, 'alice@example.com', 'Alice Smith'), (2, 'bob@example.com', 'Bob Jones')");
            sSt.execute("INSERT INTO orders VALUES (10, 1, 19.95), (11, 2, 42.50)");

            tSt.execute("CREATE TABLE customers (id INT PRIMARY KEY, email VARCHAR(120) NOT NULL, full_name VARCHAR(80) NOT NULL)");
            tSt.execute("CREATE TABLE orders (order_id INT PRIMARY KEY, customer_id INT NOT NULL REFERENCES customers(id), amount DECIMAL(10,2) NOT NULL)");

            Path ws = Files.createDirectories(tempDir.resolve("cm-ws"));
            Files.writeString(ws.resolve("schema.sql"), DDL, StandardCharsets.UTF_8);
            Path proj = ws.resolve("sdg-project.yaml");
            Files.writeString(proj, """
                    name: cm-parity
                    dialect: POSTGRESQL
                    referenceDate: "2026-01-01"
                    seed: 77
                    ddlFiles:
                      - schema.sql
                    masking:
                      tables:
                        customers:
                          email: FPE_FORMAT
                          full_name: FULL_NAME
                    """, StandardCharsets.UTF_8);

            Path cmOut = tempDir.resolve("cm-out");
            ExecResult res = execCli(
                    "copy-mask",
                    "-p", proj.toString(),
                    "--source-url", srcUrl, "--source-user", "sa", "--source-password", "",
                    "--target-url", tgtUrl, "--target-user", "sa", "--target-password", "",
                    "-f", "JDBC,DELTA,CDC_DEBEZIUM,DOCUMENT_NDJSON,ELASTICSEARCH_BULK",
                    "-o", cmOut.toString(),
                    "--mask-secret", "super-secret-fpe-key-32-chars!!",
                    "--no-color"
            );
            assertThat(res.exitCode()).as("stderr=%s", res.stderr()).isZero();

            Set<String> jdbcEmails = new LinkedHashSet<>();
            try (ResultSet rs = tSt.executeQuery("SELECT email FROM customers ORDER BY id")) {
                while (rs.next()) jdbcEmails.add(rs.getString(1));
            }
            assertThat(jdbcEmails).hasSize(2).doesNotContain("alice@example.com", "bob@example.com");

            Set<String> cdcEmails = new LinkedHashSet<>();
            for (String line : Files.readAllLines(cmOut.resolve("debezium-cdc/sdg.public.customers.ndjson"))) {
                cdcEmails.add(CliContext.JSON.readTree(line).path("payload").path("after").path("email").asString());
            }
            assertThat(cdcEmails).isEqualTo(jdbcEmails);

            Set<String> docEmails = new LinkedHashSet<>();
            for (String line : Files.readAllLines(cmOut.resolve("documents/public.customers.ndjson"))) {
                JsonNode doc = CliContext.JSON.readTree(line);
                docEmails.add(doc.path("email").asString());
                assertThat(doc.path("orders")).hasSize(1);
            }
            assertThat(docEmails).isEqualTo(jdbcEmails);
            assertThat(Files.exists(cmOut.resolve("delta/public.customers/_delta_log/00000000000000000000.json"))).isTrue();
            assertThat(Files.exists(cmOut.resolve("elasticsearch/public.customers.mapping.json"))).isTrue();
        } finally {
            DriverManager.deregisterDriver(bridgeDriver);
        }
    }

    @Test
    void reduceShardsConsolidatesReportsKllSketchesDeltaLogsAndSignsMerkleAttestation(@TempDir Path tempDir) throws Exception {
        Path ws = Files.createDirectories(tempDir.resolve("shard-ws"));
        Files.writeString(ws.resolve("schema.sql"), DDL.replace(" UNIQUE", ""), StandardCharsets.UTF_8);
        Path proj = ws.resolve("sdg-project.yaml");
        Files.writeString(proj, """
                name: sharded-demo
                dialect: POSTGRESQL
                referenceDate: "2026-01-01"
                seed: 2026
                ddlFiles:
                  - schema.sql
                tables:
                  customers:
                    rows: 12
                  orders:
                    rows: 24
                """, StandardCharsets.UTF_8);

        Path shardsRoot = tempDir.resolve("shards");
        for (int s = 0; s < 3; s++) {
            ExecResult g = execCli(
                    "generate",
                    "-p", proj.toString(),
                    "-f", "DELTA",
                    "-o", shardsRoot.toString(),
                    "--shard-count", "3",
                    "--shard-index", Integer.toString(s),
                    "--shard-mode", "ROOT_RANGE",
                    "--shard-root", "customers"
            );
            assertThat(g.exitCode()).as("shard %d stderr=%s", s, g.stderr()).isZero();

            KllSketch sk = new KllSketch(64, 100L + s);
            for (int v = 1; v <= 50; v++) {
                sk.add(s * 50.0 + v);
            }
            Path shardDir = shardsRoot.resolve(String.format("shard-%04d", s));
            Files.writeString(shardDir.resolve("kll-sketches.json"),
                    CliContext.JSON.writeValueAsString(Map.of("orders.amount", sk.toJson())),
                    StandardCharsets.UTF_8);
        }

        Path keyFile = tempDir.resolve("keys/signing.pem");
        Path reducedOut = tempDir.resolve("reduced");
        ExecResult reduceRes = execCli(
                "--json",
                "reduce-shards",
                "-i", shardsRoot.toString(),
                "-o", reducedOut.toString(),
                "--expected-shards", "3",
                "--signing-key", keyFile.toString(),
                "--delta"
        );
        assertThat(reduceRes.exitCode()).as("stderr=%s", reduceRes.stderr()).isZero();

        JsonNode reduceJson = CliContext.JSON.readTree(reduceRes.stdout());
        assertThat(reduceJson.get("shardCount").asInt()).isEqualTo(3);
        assertThat(reduceJson.get("totalRowsGenerated").asLong()).isEqualTo(36L);
        assertThat(reduceJson.get("deltaTablesConsolidated").asInt()).isEqualTo(2);
        assertThat(reduceJson.get("mergedSketches").asInt()).isEqualTo(1);

        // Verify consolidated Delta _delta_log references 3 part files per table
        List<String> deltaLogLines = Files.readAllLines(
                reducedOut.resolve("public.customers/_delta_log/00000000000000000000.json"));
        long addCount = deltaLogLines.stream().filter(l -> l.contains("\"add\"")).count();
        assertThat(addCount).isEqualTo(3L);

        // Verify consolidated KLL sketches
        JsonNode sketchesNode = CliContext.JSON.readTree(Files.readString(reducedOut.resolve("consolidated-sketches.json")));
        assertThat(sketchesNode.path("orders.amount").path("count").asLong()).isEqualTo(150L);

        // Verify Ed25519 signature over RFC 8785 JCS canonicalPayload
        JsonNode att = CliContext.JSON.readTree(Files.readString(reducedOut.resolve("merkle-attestation.json")));
        String canonicalPayload = att.get("canonicalPayload").asString();
        String sigB64 = att.get("signature").asString();
        String jwkX = att.get("publicJwk").get("x").asString();
        PublicKey pubKey = LocalEd25519KeyProvider.publicKeyFromBase64UrlX(jwkX);
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(pubKey);
        verifier.update(canonicalPayload.getBytes(StandardCharsets.UTF_8));
        assertThat(verifier.verify(Base64.getUrlDecoder().decode(sigB64))).isTrue();

        // Also verify Merkle root independently
        List<MerkleTreeDigest.ArtifactDigest> digests = new java.util.ArrayList<>();
        for (JsonNode a : att.get("payload").get("artifacts")) {
            digests.add(new MerkleTreeDigest.ArtifactDigest(
                    a.get("relativePath").asString(), a.get("sha256").asString(), a.get("byteSize").asLong()));
        }
        assertThat(MerkleTreeDigest.computeMerkleRoot(digests))
                .isEqualTo(att.get("payload").get("merkleRoot").asString());

        // Error case: non-contiguous shards
        Path gapDir = Files.createDirectories(tempDir.resolve("gap-shards"));
        Files.createDirectories(gapDir.resolve("shard-0000"));
        Files.createDirectories(gapDir.resolve("shard-0002"));
        ExecResult gapRes = execCli("reduce-shards", "-i", gapDir.toString(), "-o", tempDir.resolve("gap-out").toString());
        assertThat(gapRes.exitCode()).isNotZero();
    }

    private static Path buildPluginSinkJar(Path buildDir, Path outputJar) throws Exception {
        Path srcDir = buildDir.resolve("src/customsink");
        Path classesDir = buildDir.resolve("classes");
        Files.createDirectories(srcDir);
        Files.createDirectories(classesDir);

        String src = """
                package customsink;
                import dev.sdg.core.generator.*;
                import dev.sdg.core.plugin.*;
                import java.io.*;
                import java.nio.charset.StandardCharsets;
                import java.nio.file.*;

                public final class TestSinkProvider implements RowSinkProvider {
                    @Override public String formatId() { return "CUSTOM_NDJSON"; }
                    @Override public String displayName() { return "Custom Test Sink"; }
                    @Override public RowSink create(PluginSinkContext ctx) {
                        Path outFile = ctx.outputDir().resolve("custom-rows.txt");
                        try {
                            Files.createDirectories(ctx.outputDir());
                            BufferedWriter bw = Files.newBufferedWriter(outFile, StandardCharsets.UTF_8);
                            return new RowSink() {
                                @Override public void onRow(GeneratedRow row) {
                                    try {
                                        bw.write(row.tableId().name() + ":" + row.rowIndex());
                                        bw.newLine();
                                    } catch (IOException e) { throw new UncheckedIOException(e); }
                                }
                                @Override public void flush() {
                                    try { bw.flush(); } catch (IOException e) { throw new UncheckedIOException(e); }
                                }
                                @Override public void onTableEnd(dev.sdg.core.schema.TableDef t, long n) {
                                    try { bw.flush(); } catch (IOException e) { throw new UncheckedIOException(e); }
                                }
                            };
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }
                }
                """;
        Path javaFile = srcDir.resolve("TestSinkProvider.java");
        Files.writeString(javaFile, src, StandardCharsets.UTF_8);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).isNotNull();
        int rc = compiler.run(null, null, null,
                "-cp", System.getProperty("java.class.path"),
                "-d", classesDir.toString(),
                javaFile.toString());
        assertThat(rc).isZero();

        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(outputJar))) {
            try (var walk = Files.walk(classesDir)) {
                for (Path p : walk.filter(Files::isRegularFile).toList()) {
                    String entryName = classesDir.relativize(p).toString().replace('\\', '/');
                    jos.putNextEntry(new JarEntry(entryName));
                    jos.write(Files.readAllBytes(p));
                    jos.closeEntry();
                }
            }
            jos.putNextEntry(new JarEntry("META-INF/services/dev.sdg.core.plugin.RowSinkProvider"));
            jos.write("customsink.TestSinkProvider\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return outputJar;
    }

    private static ExecResult execCli(String... args) {
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        StringWriter picoOut = new StringWriter();
        StringWriter picoErr = new StringWriter();
        System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        int exitCode;
        try {
            CommandLine cli = new CommandLine(new SdgCli());
            cli.setOut(new PrintWriter(picoOut, true));
            cli.setErr(new PrintWriter(picoErr, true));
            exitCode = cli.execute(args);
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
        return new ExecResult(
                exitCode,
                outBuf.toString(StandardCharsets.UTF_8) + picoOut,
                errBuf.toString(StandardCharsets.UTF_8) + picoErr);
    }
}
