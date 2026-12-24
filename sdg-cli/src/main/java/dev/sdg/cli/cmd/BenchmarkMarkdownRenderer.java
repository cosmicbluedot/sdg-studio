package dev.sdg.cli.cmd;

import java.util.List;
import java.util.Map;

/**
 * Markdown report renderers for standard and enterprise chaos {@code sdg benchmark} runs.
 */
final class BenchmarkMarkdownRenderer {

    private BenchmarkMarkdownRenderer() {}

    static String renderStandardMarkdown(
            Map<String, Object> env,
            List<Map<String, Object>> generation,
            List<Map<String, Object>> fpe,
            List<Map<String, Object>> jdbc
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("# SDG Studio — Reproducible Scale Benchmarks\n\n");
        sb.append("Measured directly by `sdg benchmark` (see `benchmarks/run-scale-benchmark.sh` to reproduce on your hardware).\n\n");
        sb.append("## Test Environment\n\n");
        sb.append("| Property | Value |\n|---|---|\n");
        sb.append("| **Timestamp (UTC)** | `").append(env.get("timestampUtc")).append("` |\n");
        sb.append("| **OS / Architecture** | `").append(env.get("os")).append("` |\n");
        sb.append("| **Runtime** | `").append(env.get("runtime")).append("` |\n");
        sb.append("| **CPU Cores** | `").append(env.get("availableProcessors")).append("` |\n");
        sb.append("| **Max JVM Heap** | `").append(env.get("maxMemoryMb")).append(" MB` |\n");
        sb.append("| **Seed / Warmup / Iterations** | `").append(env.get("seed")).append("` / `")
                .append(env.get("warmupIterations")).append("` / `").append(env.get("measuredIterations")).append("` |\n\n");

        sb.append("## 1. Multi-Table Relational Generation (FKs + Log-Normal/Normal Curves + CHECK Constraints)\n\n");
        sb.append("| Export Sink | Rows Generated | Median Duration | Median Throughput | Peak Throughput | Output Size |\n");
        sb.append("|---|---:|---:|---:|---:|---:|\n");
        for (Map<String, Object> r : generation) {
            sb.append(String.format("| `%s` | %,d | %,d ms | **%,d rows/s** | %,d rows/s | %.2f MB |%n",
                    r.get("sink"), ((Number) r.get("actualRows")).longValue(),
                    ((Number) r.get("medianDurationMs")).longValue(),
                    ((Number) r.get("medianRowsPerSec")).longValue(),
                    ((Number) r.get("peakRowsPerSec")).longValue(),
                    ((Number) r.get("outputMb")).doubleValue()));
        }

        if (!fpe.isEmpty()) {
            sb.append("\n## 2. Format-Preserving Encryption (Bijective HMAC-SHA256 Feistel Cipher)\n\n");
            sb.append("| Cipher Mode | Operations | Duration | Throughput |\n|---|---:|---:|---:|\n");
            for (Map<String, Object> f : fpe) {
                sb.append(String.format("| %s | %,d | %,d ms | **%,d ops/s** |%n",
                        f.get("cipher"), ((Number) f.get("operations")).longValue(),
                        ((Number) f.get("durationMs")).longValue(),
                        ((Number) f.get("opsPerSec")).longValue()));
            }
        }

        if (!jdbc.isEmpty()) {
            sb.append("\n## 3. Live Database Ingestion (Native Bulk Loader vs. JDBC Batch)\n\n");
            sb.append("| Mode | Dialect | Active Loader | Rows Loaded | Duration | Throughput |\n");
            sb.append("|---|---|---|---:|---:|---:|\n");
            for (Map<String, Object> j : jdbc) {
                sb.append(String.format("| `%s` | `%s` | `%s` | %,d | %,d ms | **%,d rows/s** |%n",
                        j.get("mode"), j.get("dialect"), j.get("loader"),
                        ((Number) j.get("rowsLoaded")).longValue(),
                        ((Number) j.get("durationMs")).longValue(),
                        ((Number) j.get("rowsPerSec")).longValue()));
            }
        }
        sb.append("\n## Reproduce Locally\n\n```bash\n./benchmarks/run-scale-benchmark.sh\n```\n");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    static String renderEnterpriseMarkdown(Map<String, Object> payload) {
        Map<String, Object> env = (Map<String, Object>) payload.get("environment");
        List<Map<String, Object>> runs = (List<Map<String, Object>>) payload.get("runs");
        StringBuilder sb = new StringBuilder();
        sb.append("# SDG Studio — Enterprise Chaos Benchmark Report\n\n");
        sb.append("| Metric | Value |\n|---|---|\n");
        sb.append("| **Tables / Pods** | `").append(payload.get("tables")).append("` (`")
                .append(payload.get("pods")).append("` pods, `").append(payload.get("ruledPods")).append("` fully ruled) |\n");
        sb.append("| **Active Business Rules** | `").append(payload.get("totalRules")).append("` |\n");
        sb.append("| **Streaming Invariants** | `").append(payload.get("invariantsCount")).append("` |\n");
        sb.append("| **Broken FK Cycles** | `").append(payload.get("brokenCyclesCount")).append("` |\n");
        sb.append("| **Build / Validate / Plan** | `").append(payload.get("buildMs")).append(" ms` / `")
                .append(payload.get("validateMs")).append(" ms` / `").append(payload.get("planMs")).append(" ms` |\n");
        sb.append("| **Runtime / Max Heap** | `").append(env.get("runtime")).append("` / `")
                .append(env.get("maxMemoryMb")).append(" MB` |\n\n");

        sb.append("| Sink | Rows | Duration | Throughput | Peak Heap | GC | Invariants |\n");
        sb.append("|---|---:|---:|---:|---:|---:|---:|\n");
        for (Map<String, Object> r : runs) {
            sb.append(String.format("| `%s` | %,d | %,d ms | **%,d rows/s** | %d/%d MB | %d (%d ms) | %d/%d |%n",
                    r.get("sink"),
                    ((Number) r.get("rowsGenerated")).longValue(),
                    ((Number) r.get("durationMs")).longValue(),
                    ((Number) r.get("rowsPerSec")).longValue(),
                    ((Number) r.get("peakUsedHeapMb")).longValue(),
                    ((Number) r.get("maxHeapMb")).longValue(),
                    ((Number) r.get("gcCount")).longValue(),
                    ((Number) r.get("gcTimeMs")).longValue(),
                    ((Number) r.get("invariantsPassed")).intValue(),
                    ((Number) r.get("invariantsTotal")).intValue()));
        }
        return sb.toString();
    }
}
