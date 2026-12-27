package dev.sdg.cli.cmd;

import dev.sdg.cli.SdgCli;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class V011CliProjectionsAndEdgeCasesTest {

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    private static final String DDL = """
            CREATE TABLE customers (
                id INT PRIMARY KEY,
                email VARCHAR(120) NOT NULL,
                full_name VARCHAR(80) NOT NULL
            );
            CREATE TABLE orders (
                order_id INT PRIMARY KEY,
                customer_id INT NOT NULL REFERENCES customers(id),
                amount DECIMAL(10, 2) NOT NULL
            );
            """;

    @Test
    void exercisesTargetProjectionsWarehouseDdlDialectsAndErrorPaths(@TempDir Path tempDir) throws Exception {
        Path ws = Files.createDirectories(tempDir.resolve("proj-ws"));
        Files.writeString(ws.resolve("schema.sql"), DDL, StandardCharsets.UTF_8);
        Path proj = ws.resolve("sdg-project.yaml");
        Files.writeString(proj, """
                name: proj-v11
                dialect: POSTGRESQL
                referenceDate: "2026-01-01"
                seed: 99
                ddlFiles:
                  - schema.sql
                tables:
                  customers:
                    rows: 4
                  orders:
                    rows: 6
                targetProjections:
                  - type: CDC_DEBEZIUM
                    topicPrefix: "cdc.v11"
                    deleteEventRate: 0.25
                  - type: DOCUMENT_NDJSON
                    rootTable: "customers"
                    maxEmbeddedChildren: 5
                  - type: ELASTICSEARCH_BULK
                    rootTable: "customers"
                    indexPrefix: "idx"
                """, StandardCharsets.UTF_8);

        Path outAll = tempDir.resolve("out-all");
        Path repJson = tempDir.resolve("reports/gen.json");
        Path repMd = tempDir.resolve("reports/gen.md");
        ExecResult genAll = execCli(
                "generate",
                "-p", proj.toString(),
                "-f", "SQL,CSV,JSON,NDJSON,PARQUET,CDC_DEBEZIUM,DOCUMENT_NDJSON,ELASTICSEARCH_BULK",
                "-o", outAll.toString(),
                "--warehouse-ddl", "BIGQUERY",
                "--warehouse-uri-prefix", "gs://demo-bkt/v11",
                "--report-json", repJson.toString(),
                "--report-md", repMd.toString()
        );
        assertThat(genAll.exitCode()).as("stderr=%s", genAll.stderr()).isZero();
        assertThat(Files.exists(outAll.resolve("debezium-cdc/cdc.v11.public.customers.ndjson"))).isTrue();
        assertThat(Files.exists(outAll.resolve("elasticsearch/idx_public.customers.bulk.ndjson"))).isTrue();
        assertThat(Files.exists(outAll.resolve("warehouse-ddl/load-bigquery.sql"))).isTrue();
        assertThat(Files.exists(repJson)).isTrue();
        assertThat(Files.exists(repMd)).isTrue();

        Path outDbr = tempDir.resolve("out-dbr");
        assertThat(execCli("generate", "-p", proj.toString(), "-f", "PARQUET", "-o", outDbr.toString(),
                "--warehouse-ddl", "DATABRICKS", "--warehouse-uri-prefix", "s3://demo/dbr").exitCode()).isZero();
        assertThat(Files.exists(outDbr.resolve("warehouse-ddl/load-databricks.sql"))).isTrue();

        Path outRs = tempDir.resolve("out-rs");
        assertThat(execCli("generate", "-p", proj.toString(), "-f", "PARQUET", "-o", outRs.toString(),
                "--warehouse-ddl", "REDSHIFT", "--warehouse-uri-prefix", "s3://demo/rs",
                "--warehouse-iam-role", "arn:aws:iam::123456789012:role/rs").exitCode()).isZero();
        assertThat(Files.exists(outRs.resolve("warehouse-ddl/load-redshift.sql"))).isTrue();

        // Unknown --plugin-format fails cleanly
        ExecResult badPlugin = execCli("generate", "-p", proj.toString(), "-f", "CSV",
                "--plugin-format", "UNKNOWN_FMT", "-o", tempDir.resolve("out-bad").toString());
        assertThat(badPlugin.exitCode()).isNotZero();

        // Tier-A CLI subcommands via DialectIdConverter
        Path duckWs = tempDir.resolve("duck-demo");
        assertThat(execCli("init", duckWs.toString(), "--dialect", "duckdb").exitCode()).isZero();
        assertThat(execCli("validate", "-p", duckWs.resolve("sdg-project.yaml").toString()).exitCode()).isZero();
        assertThat(execCli("plan", "-p", duckWs.resolve("sdg-project.yaml").toString()).exitCode()).isZero();
        assertThat(execCli("inspect", "-d", ws.resolve("schema.sql").toString(), "--dialect", "mariadb").exitCode()).isZero();
        assertThat(execCli("inspect", "-d", ws.resolve("schema.sql").toString(), "--dialect", "cockroachdb").exitCode()).isZero();
    }

    @Test
    void reduceShardsHumanOutputKeyDirAndErrorBranches(@TempDir Path tempDir) throws Exception {
        Path ws = Files.createDirectories(tempDir.resolve("s-ws"));
        Files.writeString(ws.resolve("schema.sql"), DDL, StandardCharsets.UTF_8);
        Path proj = ws.resolve("sdg-project.yaml");
        Files.writeString(proj, """
                name: s-demo
                dialect: POSTGRESQL
                referenceDate: "2026-01-01"
                seed: 55
                ddlFiles:
                  - schema.sql
                tables:
                  customers:
                    rows: 6
                  orders:
                    rows: 8
                """, StandardCharsets.UTF_8);

        Path shardsRoot = tempDir.resolve("shards");
        for (int s = 0; s < 2; s++) {
            assertThat(execCli("generate", "-p", proj.toString(), "-f", "CSV", "-o", shardsRoot.toString(),
                    "--shard-count", "2", "--shard-index", Integer.toString(s),
                    "--shard-mode", "ROOT_RANGE", "--shard-root", "customers").exitCode()).isZero();
        }

        Path out = tempDir.resolve("reduced-text");
        Path keyDir = Files.createDirectories(tempDir.resolve("key-dir"));
        Path rJson = tempDir.resolve("extra/r.json");
        Path rMd = tempDir.resolve("extra/r.md");
        ExecResult textRes = execCli(
                "reduce-shards",
                "-i", shardsRoot.toString(),
                "-o", out.toString(),
                "--expected-shards", "2",
                "--key-dir", keyDir.toString(),
                "--report-json", rJson.toString(),
                "--report-md", rMd.toString()
        );
        assertThat(textRes.exitCode()).as("stderr=%s", textRes.stderr()).isZero();
        assertThat(textRes.stdout()).contains("Reduced 2 shards");
        assertThat(Files.exists(rJson)).isTrue();
        assertThat(Files.exists(rMd)).isTrue();
        assertThat(Files.exists(out.resolve("merkle-attestation.json"))).isTrue();

        // Error branches: missing dir, empty dir, bad expected-shards, mismatched expected-shards, missing quality-report
        assertThat(execCli("reduce-shards", "-i", tempDir.resolve("missing").toString(), "-o", out.toString()).exitCode()).isNotZero();
        Path emptyDir = Files.createDirectories(tempDir.resolve("empty-shards"));
        assertThat(execCli("reduce-shards", "-i", emptyDir.toString(), "-o", out.toString()).exitCode()).isNotZero();
        assertThat(execCli("reduce-shards", "-i", shardsRoot.toString(), "-o", out.toString(), "--expected-shards", "0").exitCode()).isNotZero();
        assertThat(execCli("reduce-shards", "-i", shardsRoot.toString(), "-o", out.toString(), "--expected-shards", "1").exitCode()).isNotZero();
        Path noRep = Files.createDirectories(tempDir.resolve("no-report"));
        Files.createDirectories(noRep.resolve("shard-0000"));
        assertThat(execCli("reduce-shards", "-i", noRep.toString(), "-o", out.toString()).exitCode()).isNotZero();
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
