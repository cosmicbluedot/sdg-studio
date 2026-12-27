package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.parser.DriverLoader;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Generates a secret-scrubbed diagnostic ZIP bundle ({@code sdg support-bundle}) containing
 * runtime metadata, driver checks, sanitized project YAML, checkpoint ledgers, and log snippets.
 */
@Command(
        name = "support-bundle",
        description = "Collect a secret-scrubbed diagnostic ZIP bundle for support and troubleshooting."
)
public final class SupportBundleCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;

    @Option(names = {"-p", "--project"}, description = "Optional sdg-project.yaml to include (scrubbed)")
    Path projectFile;

    @Option(names = {"-o", "--output"}, defaultValue = "./sdg-support-bundle.zip", description = "Output ZIP file path")
    Path outputZip;

    @Option(names = "--checkpoint-dir", description = "Optional Copy-and-Mask checkpoint directory to include (scrubbed)")
    Path checkpointDir;

    @Option(names = "--include-logs", split = ",", description = "Optional log files or directories to include (scrubbed)")
    List<Path> includeLogs;

    @Option(names = "--drivers-dir", description = "Optional external JDBC drivers directory")
    Path driversDir;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        if (driversDir != null && Files.isDirectory(driversDir)) {
            DriverLoader.loadDriversFromDirectory(driversDir);
        }

        Path absOut = outputZip.toAbsolutePath().normalize();
        Path parentDir = absOut.getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }

        List<String> includedEntries = new ArrayList<>();
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(absOut), StandardCharsets.UTF_8)) {
            Map<String, Object> envInfo = collectEnvironmentInfo();
            writeScrubbedEntry(zos, "environment.json",
                    CliContext.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(envInfo), includedEntries);

            if (projectFile != null && Files.isRegularFile(projectFile)) {
                String rawYaml = Files.readString(projectFile, StandardCharsets.UTF_8);
                writeScrubbedEntry(zos, "project/" + projectFile.getFileName(), rawYaml, includedEntries);
            }

            if (checkpointDir != null && Files.isDirectory(checkpointDir)) {
                try (Stream<Path> walk = Files.list(checkpointDir)) {
                    for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                        Path fn = p.getFileName();
                        String name = fn != null ? fn.toString() : "";
                        if (name.endsWith(".json")) {
                            writeScrubbedEntry(zos, "checkpoints/" + name,
                                    Files.readString(p, StandardCharsets.UTF_8), includedEntries);
                        }
                    }
                }
            }

            if (includeLogs != null) {
                for (Path logPath : includeLogs) {
                    if (logPath == null || !Files.exists(logPath)) continue;
                    if (Files.isDirectory(logPath)) {
                        try (Stream<Path> walk = Files.walk(logPath, 2)) {
                            for (Path f : walk.filter(Files::isRegularFile).sorted().toList()) {
                                writeLogEntry(zos, "logs/" + logPath.relativize(f).toString().replace('\\', '/'),
                                        f, includedEntries);
                            }
                        }
                    } else if (Files.isRegularFile(logPath)) {
                        writeLogEntry(zos, "logs/" + logPath.getFileName(), logPath, includedEntries);
                    }
                }
            }

            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("generatedAt", Instant.now().toString());
            manifest.put("bundleVersion", "1");
            manifest.put("entries", includedEntries);
            writeScrubbedEntry(zos, "manifest.json",
                    CliContext.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(manifest), null);
        }

        long bytes = Files.size(absOut);
        if (ctx.json) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("outputPath", absOut.toString());
            out.put("sizeBytes", bytes);
            out.put("entryCount", includedEntries.size() + 1);
            out.put("entries", includedEntries);
            ctx.printJson(out);
        } else {
            ctx.info(ctx.okTag("Support bundle created") + ": " + absOut + " (" + bytes + " bytes, "
                    + (includedEntries.size() + 1) + " entries)");
        }
        return 0;
    }

    private static Map<String, Object> collectEnvironmentInfo() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("collectedAt", Instant.now().toString());
        info.put("javaVersion", System.getProperty("java.version"));
        info.put("javaVendor", System.getProperty("java.vendor"));
        info.put("osName", System.getProperty("os.name"));
        info.put("osArch", System.getProperty("os.arch"));
        info.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        info.put("maxMemoryBytes", Runtime.getRuntime().maxMemory());

        Map<String, Boolean> drivers = new LinkedHashMap<>();
        drivers.put("PostgreSQL", isClassAvailable("org.postgresql.Driver"));
        drivers.put("MySQL", isClassAvailable("com.mysql.cj.jdbc.Driver"));
        drivers.put("SQL Server", isClassAvailable("com.microsoft.sqlserver.jdbc.SQLServerDriver"));
        drivers.put("IBM DB2", isClassAvailable("com.ibm.db2.jcc.DB2Driver"));
        drivers.put("Oracle", isClassAvailable("oracle.jdbc.OracleDriver"));
        info.put("jdbcDrivers", drivers);
        return info;
    }

    private static boolean isClassAvailable(String className) {
        try {
            Class.forName(className, false, Thread.currentThread().getContextClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static void writeLogEntry(
            ZipOutputStream zos, String entryName, Path file, List<String> included
    ) throws IOException {
        if (Files.size(file) > 5L * 1024 * 1024) {
            byte[] all = Files.readAllBytes(file);
            int start = Math.max(0, all.length - 1024 * 1024);
            String tail = new String(all, start, all.length - start, StandardCharsets.UTF_8);
            writeScrubbedEntry(zos, entryName, "...[truncated]...\n" + tail, included);
            return;
        }
        writeScrubbedEntry(zos, entryName, Files.readString(file, StandardCharsets.UTF_8), included);
    }

    private static void writeScrubbedEntry(
            ZipOutputStream zos, String entryName, String rawContent, List<String> included
    ) throws IOException {
        String scrubbed = SupportBundleScrubber.scrub(rawContent);
        ZipEntry entry = new ZipEntry(entryName);
        zos.putNextEntry(entry);
        zos.write(scrubbed.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
        if (included != null) {
            included.add(entryName);
        }
    }
}
