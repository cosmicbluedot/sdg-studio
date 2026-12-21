package dev.sdg.core.generator;

import de.siegmar.fastcsv.reader.CsvReader;
import de.siegmar.fastcsv.reader.CsvRecord;
import dev.sdg.core.api.PublicApi;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Streaming RFC-4180 CSV loader backed by FastCSV for {@code TableMode.SEED_FILE} and correlated
 * lookup tables. Preserves exact cell whitespace, embedded newlines, quotes, backslashes, and
 * UTF-8 / supplementary Unicode characters without lossy {@code .trim()} calls.
 */
@PublicApi
public final class SeedFileLoader {

    private SeedFileLoader() {}

    /**
     * Streams coerced rows from an RFC-4180 UTF-8 CSV file into {@code rowConsumer} without
     * loading the entire file into memory.
     */
    public static void streamCsv(Path csvPath, TableDef table, Consumer<Map<String, Object>> rowConsumer)
            throws IOException {
        Objects.requireNonNull(csvPath, "csvPath");
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(rowConsumer, "rowConsumer");

        try (CsvReader<CsvRecord> reader = CsvReader.builder()
                .skipEmptyLines(true)
                .ofCsvRecord(csvPath, StandardCharsets.UTF_8)) {
            Iterator<CsvRecord> it = reader.iterator();
            if (!it.hasNext()) {
                return;
            }
            List<String> headers = extractHeaders(it.next());
            List<String> colKeys = new ArrayList<>(headers.size());
            List<LogicalType> colTypes = new ArrayList<>(headers.size());
            for (String header : headers) {
                Optional<ColumnDef> col = table.findColumn(header);
                colKeys.add(col.map(ColumnDef::name).orElse(header));
                colTypes.add(col.map(ColumnDef::logicalType).orElse(null));
            }
            while (it.hasNext()) {
                CsvRecord record = it.next();
                int count = Math.min(headers.size(), record.getFieldCount());
                Map<String, Object> row = LinkedHashMap.newLinkedHashMap(count);
                for (int c = 0; c < count; c++) {
                    String rawVal = record.getField(c);
                    LogicalType type = colTypes.get(c);
                    Object coerced = type != null ? coerce(rawVal, type) : rawVal;
                    row.put(colKeys.get(c), coerced);
                }
                rowConsumer.accept(row);
            }
        }
    }

    public static List<Map<String, Object>> loadCsv(Path csvPath, TableDef table) throws IOException {
        List<Map<String, Object>> rows = new ArrayList<>();
        streamCsv(csvPath, table, rows::add);
        return rows;
    }

    /**
     * Loads a raw RFC-4180 UTF-8 CSV file into a list of header-to-string-value maps (case-preserving
     * trimmed headers, untrimmed cell values) for correlated custom lookup groups.
     */
    public static List<Map<String, String>> loadRawCsv(Path csvPath) throws IOException {
        Objects.requireNonNull(csvPath, "csvPath");
        List<Map<String, String>> rows = new ArrayList<>();
        try (CsvReader<CsvRecord> reader = CsvReader.builder()
                .skipEmptyLines(true)
                .ofCsvRecord(csvPath, StandardCharsets.UTF_8)) {
            Iterator<CsvRecord> it = reader.iterator();
            if (!it.hasNext()) {
                return rows;
            }
            List<String> headers = extractHeaders(it.next());
            while (it.hasNext()) {
                CsvRecord record = it.next();
                int count = Math.min(headers.size(), record.getFieldCount());
                Map<String, String> row = LinkedHashMap.newLinkedHashMap(count);
                for (int c = 0; c < count; c++) {
                    row.put(headers.get(c), record.getField(c));
                }
                rows.add(row);
            }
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

    private static List<String> extractHeaders(CsvRecord headerRecord) {
        int count = headerRecord.getFieldCount();
        List<String> headers = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String h = headerRecord.getField(i);
            if (i == 0 && h.startsWith("\uFEFF")) {
                h = h.substring(1);
            }
            headers.add(h.trim());
        }
        return headers;
    }
}
