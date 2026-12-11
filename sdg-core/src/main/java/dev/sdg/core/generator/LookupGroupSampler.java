package dev.sdg.core.generator;

import dev.sdg.core.config.TableConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Loads and samples correlated custom lookup CSV tables (optionally weighted) for multi-column
 * realistic tuple generation.
 */
final class LookupGroupSampler {

    private final List<Map<String, Object>> coercedRows;
    private final double[] cumulativeWeights;
    private final double totalWeight;

    private LookupGroupSampler(List<Map<String, Object>> coercedRows, double[] cumulativeWeights, double totalWeight) {
        this.coercedRows = coercedRows;
        this.cumulativeWeights = cumulativeWeights;
        this.totalWeight = totalWeight;
    }

    static List<LookupGroupSampler> loadForTable(TableConfig tc, TableDef table, Path workspaceDir) throws IOException {
        if (tc.getLookupGroups() == null || tc.getLookupGroups().isEmpty()) return List.of();
        List<LookupGroupSampler> out = new ArrayList<>();
        for (TableConfig.LookupGroupConfig lg : tc.getLookupGroups()) {
            if (lg.getCsvFile() == null || lg.getCsvFile().isBlank() || lg.getColumnMapping().isEmpty()) continue;
            Path csvPath = (workspaceDir != null) ? workspaceDir.resolve(lg.getCsvFile()) : Path.of(lg.getCsvFile());
            if (!Files.isRegularFile(csvPath)) continue;
            List<Map<String, String>> rawRows = SeedFileLoader.loadRawCsv(csvPath);
            if (rawRows.isEmpty()) continue;

            List<Map<String, Object>> coercedRows = new ArrayList<>(rawRows.size());
            double[] cumWeights = (lg.getWeightColumn() != null && !lg.getWeightColumn().isBlank())
                    ? new double[rawRows.size()] : null;
            double running = 0.0;

            for (int i = 0; i < rawRows.size(); i++) {
                Map<String, String> raw = rawRows.get(i);
                Map<String, Object> mapped = new LinkedHashMap<>();
                for (Map.Entry<String, String> e : lg.getColumnMapping().entrySet()) {
                    ColumnDef cd = table.findColumn(e.getKey()).orElse(null);
                    if (cd == null) continue;
                    String cell = lookupStringCI(raw, e.getValue());
                    Object coerced = SeedFileLoader.coerce(cell, cd.logicalType());
                    if (coerced instanceof String s && cd.length() != null && cd.length() > 0 && s.length() > cd.length()) {
                        coerced = s.substring(0, cd.length());
                    }
                    mapped.put(cd.name(), coerced);
                }
                coercedRows.add(mapped);
                if (cumWeights != null) {
                    String wRaw = lookupStringCI(raw, lg.getWeightColumn());
                    double w = 1.0;
                    try {
                        if (wRaw != null && !wRaw.isBlank()) w = Math.max(0.01, Double.parseDouble(wRaw.trim()));
                    } catch (NumberFormatException ignored) {}
                    running += w;
                    cumWeights[i] = running;
                }
            }
            out.add(new LookupGroupSampler(coercedRows, cumWeights, running));
        }
        return out;
    }

    void populateRow(RandomGenerator rng, Map<String, Object> rowValues) {
        if (coercedRows.isEmpty()) return;
        int idx;
        if (cumulativeWeights != null && totalWeight > 0) {
            double roll = rng.nextDouble() * totalWeight;
            int pos = Arrays.binarySearch(cumulativeWeights, roll);
            idx = pos >= 0 ? pos : Math.min(coercedRows.size() - 1, -pos - 1);
        } else {
            idx = rng.nextInt(coercedRows.size());
        }
        rowValues.putAll(coercedRows.get(idx));
    }

    private static String lookupStringCI(Map<String, String> map, String key) {
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
    }
}
