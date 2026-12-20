package dev.sdg.core.generator;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Loads static reference/lookup table rows from RFC-4180 CSV files for {@code TableMode.SEED_FILE}.
 */
public final class SeedFileLoader {

    private SeedFileLoader() {}

    public static List<Map<String, Object>> loadCsv(Path csvPath, TableDef table) throws IOException {
        List<String> lines = Files.readAllLines(csvPath);
        if (lines.isEmpty()) return List.of();

        List<String> headers = parseCsvLine(lines.getFirst());
        List<Map<String, Object>> rows = new ArrayList<>();

        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty()) continue;
            List<String> cells = parseCsvLine(line);
            Map<String, Object> row = new LinkedHashMap<>();
            for (int c = 0; c < headers.size() && c < cells.size(); c++) {
                String header = headers.get(c).trim();
                String rawVal = cells.get(c);
                Optional<ColumnDef> col = table.findColumn(header);
                String colKey = col.map(ColumnDef::name).orElse(header);
                Object coerced = col.isPresent() ? coerce(rawVal, col.get().logicalType()) : rawVal;
                row.put(colKey, coerced);
            }
            rows.add(row);
        }
        return rows;
    }

    /**
     * Loads a raw CSV file into a list of header-to-string-value maps (case-preserving headers)
     * for correlated custom lookup groups.
     */
    public static List<Map<String, String>> loadRawCsv(Path csvPath) throws IOException {
        List<String> lines = Files.readAllLines(csvPath);
        if (lines.isEmpty()) return List.of();
        List<String> headers = parseCsvLine(lines.getFirst());
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty()) continue;
            List<String> cells = parseCsvLine(line);
            Map<String, String> row = new LinkedHashMap<>();
            for (int c = 0; c < headers.size() && c < cells.size(); c++) {
                row.put(headers.get(c).trim(), cells.get(c));
            }
            rows.add(row);
        }
        return rows;
    }

    public static Object coerce(String raw, LogicalType type) {
        if (raw == null || raw.isEmpty() || "NULL".equalsIgnoreCase(raw)) return null;
        return switch (type) {
            case INTEGER -> Integer.parseInt(raw.trim());
            case BIGINT -> Long.parseLong(raw.trim());
            case DECIMAL -> new BigDecimal(raw.trim());
            case DOUBLE -> Double.parseDouble(raw.trim());
            case BOOLEAN -> Boolean.parseBoolean(raw.trim()) || "1".equals(raw.trim());
            case DATE -> LocalDate.parse(raw.trim());
            case TIMESTAMP -> LocalDateTime.parse(raw.trim());
            default -> raw;
        };
    }

    private static List<String> parseCsvLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
            } else if (c == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }
}
