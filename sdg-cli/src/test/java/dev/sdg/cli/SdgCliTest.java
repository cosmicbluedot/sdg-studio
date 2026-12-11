package dev.sdg.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class SdgCliTest {

    @Test
    void validatesPlansAndGeneratesMultiFormatOutputsViaCli(@TempDir Path tempDir) throws Exception {
        Path projectYaml = Path.of("../examples/banking-db2-zos/sdg-project.yaml").toAbsolutePath();
        Path outDir = tempDir.resolve("out");
        Path reportJson = tempDir.resolve("report.json");
        Path reportMd = tempDir.resolve("report.md");

        CommandLine cli = new CommandLine(new SdgCli());

        assertThat(cli.execute("validate", "-p", projectYaml.toString())).isEqualTo(0);
        assertThat(cli.execute("plan", "-p", projectYaml.toString())).isEqualTo(0);

        int genExit = cli.execute(
                "generate",
                "-p", projectYaml.toString(),
                "-f", "SQL,CSV,NDJSON,PARQUET",
                "-o", outDir.toString(),
                "--report-json", reportJson.toString(),
                "--report-md", reportMd.toString()
        );
        assertThat(genExit).isEqualTo(0);
        assertThat(outDir.resolve("sql/seed.sql")).exists();
        assertThat(outDir.resolve("csv/CORE.MEMBER.csv")).exists();
        assertThat(outDir.resolve("ndjson/CORE.MEMBER.ndjson")).exists();
        assertThat(outDir.resolve("parquet/CORE.MEMBER.parquet")).exists();
        assertThat(Files.readString(reportJson)).contains("banking-db2-zos");
        assertThat(Files.readString(reportMd)).contains("# SDG Generation Quality Report");
    }
}
