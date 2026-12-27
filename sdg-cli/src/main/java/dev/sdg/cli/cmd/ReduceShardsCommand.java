package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.security.KeyProvider;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.core.security.MerkleTreeDigest;
import dev.sdg.core.security.MerkleTreeDigest.ArtifactDigest;
import dev.sdg.core.stats.KllSketch;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Stateless shard reducer consolidating {@code shard-0000..shard-XXXX} quality reports,
 * {@link KllSketch}es, Delta Lake {@code _delta_log} parts, and a signed RFC 8785 JCS
 * Merkle tree attestation ({@code merkle-attestation.json}).
 */
@Command(
        name = "reduce-shards",
        description = "Consolidate horizontal shard outputs, merge KLL sketches, unify Delta _delta_log, and emit a signed Merkle attestation."
)
public final class ReduceShardsCommand implements Callable<Integer> {

    private static final Pattern SHARD_DIR_PATTERN = Pattern.compile("^(?:shard-)?(\\d+)$");
    private static final String ATTESTATION_FILE = "merkle-attestation.json";
    private static final String CONSOLIDATED_JSON = "consolidated-report.json";
    private static final String CONSOLIDATED_MD = "consolidated-report.md";
    private static final String CONSOLIDATED_SKETCHES = "consolidated-sketches.json";

    @ParentCommand SdgCli parent;

    @Option(names = {"-i", "--shards-dir"}, required = true, description = "Root directory containing shard-0000..shard-N directories")
    Path shardsDir;

    @Option(names = {"-o", "--output"}, defaultValue = "./reduced-output", description = "Output directory for consolidated report, Delta log, and attestation")
    Path outputDir;

    @Option(names = "--expected-shards", description = "Expected contiguous shard count S (verifies 0..S-1)")
    Integer expectedShards;

    @Option(names = {"--key-dir", "--signing-key"}, description = "Path to Ed25519 signing key PEM file or directory")
    Path keyPath;

    @Option(names = "--delta", defaultValue = "false", description = "Consolidate per-shard Delta tables into unified _delta_log")
    boolean consolidateDelta;

    @Option(names = "--report-json", description = "Optional extra output path for consolidated QualityReport JSON")
    Path reportJson;

    @Option(names = "--report-md", description = "Optional extra output path for consolidated QualityReport Markdown")
    Path reportMd;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ctx.ensurePluginsLoaded();

        List<Path> shardDirs = discoverContiguousShards(shardsDir, expectedShards);
        List<QualityReport> reports = loadShardReports(shardDirs);
        QualityReport mergedReport = ShardDeltaConsolidator.mergeReports(reports);
        Map<String, KllSketch> mergedSketches = ShardDeltaConsolidator.mergeKllSketches(shardDirs);

        Files.createDirectories(outputDir);
        String jsonText = mergedReport.toJson();
        String mdText = buildMarkdownWithSketches(mergedReport, mergedSketches);
        Files.writeString(outputDir.resolve(CONSOLIDATED_JSON), jsonText, StandardCharsets.UTF_8);
        Files.writeString(outputDir.resolve(CONSOLIDATED_MD), mdText, StandardCharsets.UTF_8);

        if (reportJson != null) {
            writeParentedFile(reportJson, jsonText);
        }
        if (reportMd != null) {
            writeParentedFile(reportMd, mdText);
        }
        if (!mergedSketches.isEmpty()) {
            String sketchesJson = ShardDeltaConsolidator.JSON.writeValueAsString(
                    ShardDeltaConsolidator.buildSketchSummaryDocument(mergedSketches));
            Files.writeString(outputDir.resolve(CONSOLIDATED_SKETCHES), sketchesJson, StandardCharsets.UTF_8);
        }

        int deltaTables = consolidateDelta ? ShardDeltaConsolidator.consolidateDeltaTables(shardDirs, outputDir) : 0;

        List<ArtifactDigest> artifacts = collectOutputArtifacts(outputDir);
        String merkleRoot = MerkleTreeDigest.computeMerkleRoot(artifacts);

        KeyProvider keyProvider = resolveKeyProvider(keyPath);
        KeyProvider.SigningKey signingKey = keyProvider.activeSigningKey("reduce-shards");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schemaVersion", "1.0");
        payload.put("projectName", mergedReport.projectName());
        payload.put("seed", mergedReport.seed());
        payload.put("shardCount", shardDirs.size());
        payload.put("totalRows", mergedReport.totalRowsGenerated());
        payload.put("deltaTablesConsolidated", deltaTables);
        payload.put("merkleRoot", merkleRoot);
        payload.put("generatedAt", Instant.now().toString());
        payload.put("artifacts", artifacts.stream().map(a -> Map.of(
                "relativePath", a.relativePath(),
                "sha256", a.sha256(),
                "byteSize", a.byteSize()
        )).toList());

        String canonicalPayload = MerkleTreeDigest.canonicalizeJson(payload);
        byte[] sigBytes = keyProvider.sign(signingKey.kid(), canonicalPayload.getBytes(StandardCharsets.UTF_8));
        String signatureB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(sigBytes);

        Map<String, Object> attestation = new LinkedHashMap<>();
        attestation.put("payload", payload);
        attestation.put("canonicalPayload", canonicalPayload);
        attestation.put("algorithm", signingKey.alg());
        attestation.put("kid", signingKey.kid());
        attestation.put("publicJwk", signingKey.publicJwk());
        attestation.put("signature", signatureB64);

        Path attestationPath = outputDir.resolve(ATTESTATION_FILE);
        Files.writeString(attestationPath, ShardDeltaConsolidator.JSON.writeValueAsString(attestation),
                StandardCharsets.UTF_8);

        if (ctx.json) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("projectName", mergedReport.projectName());
            out.put("seed", mergedReport.seed());
            out.put("shardCount", shardDirs.size());
            out.put("totalRowsGenerated", mergedReport.totalRowsGenerated());
            out.put("deltaTablesConsolidated", deltaTables);
            out.put("mergedSketches", mergedSketches.size());
            out.put("merkleRoot", merkleRoot);
            out.put("attestationPath", attestationPath.toString());
            out.put("consolidatedReportJson", outputDir.resolve(CONSOLIDATED_JSON).toString());
            out.put("consolidatedReportMd", outputDir.resolve(CONSOLIDATED_MD).toString());
            ctx.printJson(out);
        } else {
            ctx.info(String.format("%s %d shards -> %d total rows (merkleRoot=%s, deltaTables=%d)",
                    ctx.okTag("Reduced"), shardDirs.size(), mergedReport.totalRowsGenerated(),
                    merkleRoot.substring(0, 12) + "...", deltaTables));
            ctx.info("  Attestation: " + attestationPath);
        }
        return 0;
    }

    static List<Path> discoverContiguousShards(Path shardsDir, Integer expectedShards) throws IOException {
        if (shardsDir == null || !Files.isDirectory(shardsDir)) {
            throw new IllegalArgumentException("Shards directory does not exist: " + shardsDir);
        }
        Map<Integer, Path> byIndex = new TreeMap<>();
        try (Stream<Path> entries = Files.list(shardsDir)) {
            for (Path p : entries.toList()) {
                if (!Files.isDirectory(p)) continue;
                Path fn = p.getFileName();
                if (fn == null) continue;
                Matcher m = SHARD_DIR_PATTERN.matcher(fn.toString());
                if (m.matches()) {
                    int idx = Integer.parseInt(m.group(1));
                    byIndex.put(idx, p);
                }
            }
        }
        if (byIndex.isEmpty()) {
            throw new IllegalArgumentException("No shard directories found in " + shardsDir);
        }
        int targetCount = expectedShards != null ? expectedShards : byIndex.size();
        if (targetCount <= 0) {
            throw new IllegalArgumentException("--expected-shards must be >= 1");
        }
        List<Path> ordered = new ArrayList<>(targetCount);
        for (int i = 0; i < targetCount; i++) {
            Path p = byIndex.get(i);
            if (p == null) {
                throw new IllegalArgumentException(
                        "Missing contiguous shard index " + i + " (expected 0.." + (targetCount - 1) + ") in " + shardsDir);
            }
            ordered.add(p);
        }
        if (expectedShards != null && byIndex.size() > targetCount) {
            throw new IllegalArgumentException(
                    "Found " + byIndex.size() + " shards in " + shardsDir + " but --expected-shards=" + targetCount);
        }
        return ordered;
    }

    private static List<QualityReport> loadShardReports(List<Path> shardDirs) throws IOException {
        List<QualityReport> reports = new ArrayList<>(shardDirs.size());
        for (Path dir : shardDirs) {
            Path reportFile = dir.resolve("quality-report.json");
            if (!Files.isRegularFile(reportFile)) {
                reportFile = dir.resolve("report.json");
            }
            if (!Files.isRegularFile(reportFile)) {
                throw new IllegalArgumentException("Missing quality-report.json in shard directory: " + dir);
            }
            reports.add(ShardDeltaConsolidator.JSON.readValue(
                    Files.readString(reportFile, StandardCharsets.UTF_8), QualityReport.class));
        }
        return reports;
    }

    private static List<ArtifactDigest> collectOutputArtifacts(Path outputDir) throws IOException {
        Path absRoot = outputDir.toAbsolutePath().normalize();
        List<ArtifactDigest> artifacts = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(absRoot)) {
            List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
            for (Path file : files) {
                String rel = absRoot.relativize(file).toString().replace('\\', '/');
                if (ATTESTATION_FILE.equals(rel)) {
                    continue;
                }
                artifacts.add(new ArtifactDigest(rel, MerkleTreeDigest.sha256Hex(file), Files.size(file)));
            }
        }
        return artifacts;
    }

    private static KeyProvider resolveKeyProvider(Path keyPath) {
        if (keyPath == null) {
            return LocalEd25519KeyProvider.ephemeral();
        }
        Path target = Files.isDirectory(keyPath) || keyPath.toString().endsWith("/")
                ? keyPath.resolve("signing-key.pem")
                : keyPath;
        return LocalEd25519KeyProvider.loadOrGenerate(target);
    }

    private static String buildMarkdownWithSketches(QualityReport report, Map<String, KllSketch> sketches) {
        String base = report.toMarkdown();
        if (sketches.isEmpty()) {
            return base;
        }
        StringBuilder sb = new StringBuilder(base);
        sb.append("\n## Consolidated KLL Quantile Sketches\n\n");
        sb.append("| Column | Count | Min | P50 | P90 | P99 | Max |\n");
        sb.append("|---|---:|---:|---:|---:|---:|---:|\n");
        for (Map.Entry<String, KllSketch> e : sketches.entrySet()) {
            KllSketch sk = e.getValue();
            if (sk.count() == 0L) continue;
            double[] q = sk.quantiles(new double[]{0.50, 0.90, 0.99});
            sb.append(String.format(java.util.Locale.ROOT,
                    "| `%s` | %d | %.4f | %.4f | %.4f | %.4f | %.4f |%n",
                    e.getKey(), sk.count(), sk.min(), q[0], q[1], q[2], sk.max()));
        }
        return sb.toString();
    }

    private static void writeParentedFile(Path target, String content) throws IOException {
        Path p = target.toAbsolutePath().normalize().getParent();
        if (p != null) Files.createDirectories(p);
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }
}
