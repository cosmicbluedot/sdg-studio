package dev.sdg.core.profiler;

import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.profiler.StatisticalProfile.*;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.DiscreteGaussianSampler.EntropySource;
import dev.sdg.core.stats.ZcdpBudgetLedger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Streaming, zero-PII statistical profiler for one or more RFC-4180 CSV files.
 * <p>
 * Streams each CSV row-by-row (including quoted fields containing commas, escaped {@code ""},
 * UTF-8 BOM, and embedded newlines) into {@link StatisticalAccumulator} using bounded memory.
 * Zero raw CSV files or rows are persisted or returned.
 */
public final class CsvProfileExtractor {

    private static final Logger log = LoggerFactory.getLogger(CsvProfileExtractor.class);

    private static final int INFERENCE_BUFFER_ROWS = 500;
    private static final DateTimeFormatter SQL_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter SQL_TS_MS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    public StatisticalProfile profileFiles(
            Map<String, Path> tableToCsvPath,
            SchemaModel optionalSchema,
            PrivacySettings privacy
    ) throws IOException {
        Objects.requireNonNull(tableToCsvPath, "tableToCsvPath must not be null");
        Map<String, InputStream> streams = new LinkedHashMap<>();
        try {
            for (Map.Entry<String, Path> e : tableToCsvPath.entrySet()) {
                streams.put(e.getKey(), Files.newInputStream(e.getValue()));
            }
            return profileStreams(streams, optionalSchema, privacy);
        } finally {
            for (InputStream in : streams.values()) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    log.debug("Failed closing CSV input stream during profiling cleanup: {}", ignored.getMessage());
                }
            }
        }
    }

    public StatisticalProfile profileStreams(
            Map<String, InputStream> tableToStream,
            SchemaModel optionalSchema,
            PrivacySettings privacy
    ) throws IOException {
        Objects.requireNonNull(tableToStream, "tableToStream must not be null");
        PrivacySettings effectivePrivacy = privacy == null ? PrivacySettings.defaults() : privacy;

        List<TableStatProfile> tables = new ArrayList<>();
        List<PiiFinding> allFindings = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        int totalSuppressed = 0;

        boolean dp = effectivePrivacy.differentialPrivacyEnabled();
        ZcdpBudgetLedger ledger = dp ? ZcdpBudgetLedger.fromEpsilon(effectivePrivacy.effectiveEpsilon()) : null;
        EntropySource entropy = EntropySource.secureRandom();
        double perTableRho = dp ? (ledger.rhoTotal() * 0.999999) / Math.max(1, tableToStream.size()) : 0.0;

        for (Map.Entry<String, InputStream> entry : tableToStream.entrySet()) {
            String rawTableName = stripCsvExtension(entry.getKey());
            BufferedReader reader = new BufferedReader(new InputStreamReader(entry.getValue(), StandardCharsets.UTF_8));
            CsvReader csv = new CsvReader(reader);
            List<String> headers = csv.nextRecord();
            if (headers == null || headers.isEmpty()) {
                notes.add("Skipped empty CSV: " + entry.getKey());
                continue;
            }
            // Strip UTF-8 BOM on first header cell if present
            if (!headers.getFirst().isEmpty() && headers.getFirst().charAt(0) == '\uFEFF') {
                headers.set(0, headers.getFirst().substring(1));
            }
            for (int i = 0; i < headers.size(); i++) {
                headers.set(i, headers.get(i).trim());
            }

            TableDef tableDef = resolveTable(optionalSchema, rawTableName);
            List<List<String>> bufferedRows = null;
            if (tableDef == null) {
                bufferedRows = new ArrayList<>();
                while (bufferedRows.size() < INFERENCE_BUFFER_ROWS) {
                    List<String> rec = csv.nextRecord();
                    if (rec == null) break;
                    if (!isBlankRecord(rec)) bufferedRows.add(rec);
                }
                tableDef = inferTableDef(rawTableName, headers, bufferedRows);
                notes.add("Table '" + rawTableName + "' was not found in project schema; inferred column types from first "
                        + bufferedRows.size() + " row(s).");
            }

            StatisticalAccumulator acc = new StatisticalAccumulator(tableDef, effectivePrivacy, ledger, perTableRho, entropy);
            List<ColumnDef> tracked = acc.trackedColumns();
            int[] headerIdxForTracked = new int[tracked.size()];
            Arrays.fill(headerIdxForTracked, -1);
            for (int i = 0; i < tracked.size(); i++) {
                String cname = tracked.get(i).name();
                for (int h = 0; h < headers.size(); h++) {
                    if (headers.get(h).equalsIgnoreCase(cname)) {
                        headerIdxForTracked[i] = h;
                        break;
                    }
                }
            }

            Object[] rowBuf = new Object[tracked.size()];
            if (bufferedRows != null) {
                for (List<String> rec : bufferedRows) {
                    feedRecord(acc, rec, headerIdxForTracked, rowBuf);
                }
                bufferedRows.clear();
            }
            List<String> rec;
            while ((rec = csv.nextRecord()) != null) {
                if (!isBlankRecord(rec)) {
                    feedRecord(acc, rec, headerIdxForTracked, rowBuf);
                }
            }

            StatisticalAccumulator.FinishedTable done = acc.finish(List.of());
            tables.add(done.profile());
            allFindings.addAll(done.piiFindings());
            totalSuppressed += done.suppressedHistograms();
        }

        PrivacyProfileEnvelope envelope;
        if (dp) {
            ZcdpBudgetLedger.ZcdpReceipt receipt = ledger.receipt();
            envelope = PrivacyProfileEnvelope.serverEnforcedZcdp(receipt);
            notes.add(String.format(Locale.ROOT,
                    "Differential privacy enabled (zCDP CKS20 Discrete Gaussian + JointExpQuantiles, target ε=%.2f, effective ε=%.3f at δ=%.0e, ρ=%.5f/%.5f across %d queries, k=%d).",
                    effectivePrivacy.effectiveEpsilon(), receipt.effectiveEpsilon(), receipt.delta(),
                    receipt.rhoSpent(), receipt.rhoTotal(), receipt.queryCount(), effectivePrivacy.kAnonymityThreshold()));
        } else {
            envelope = PrivacyProfileEnvelope.nonDpSummary();
            notes.add("k-anonymity threshold k=" + effectivePrivacy.kAnonymityThreshold()
                    + " applied; categories appearing fewer than " + effectivePrivacy.kAnonymityThreshold() + " times were suppressed.");
        }
        if (totalSuppressed > 0) {
            notes.add("Suppressed raw category histograms on " + totalSuppressed + " detected PII column(s).");
        }

        String dialect = optionalSchema != null ? optionalSchema.dialect().name() : DialectType.GENERIC.name();
        return new StatisticalProfile(
                StatisticalProfile.CURRENT_SCHEMA_VERSION,
                Instant.now().toString(),
                "CSV",
                dialect,
                effectivePrivacy,
                tables,
                allFindings,
                notes,
                envelope
        );
    }

    private static void feedRecord(StatisticalAccumulator acc, List<String> rec, int[] headerIdx, Object[] rowBuf) {
        for (int i = 0; i < headerIdx.length; i++) {
            int hi = headerIdx[i];
            rowBuf[i] = (hi >= 0 && hi < rec.size()) ? rec.get(hi) : null;
        }
        acc.addRow(rowBuf);
    }

    private static TableDef resolveTable(SchemaModel schema, String name) {
        if (schema == null || name == null || name.isBlank()) return null;
        Optional<TableDef> direct = schema.findTable(name);
        if (direct.isPresent()) return direct.get();
        String norm = name.trim();
        for (TableDef t : schema.allTables()) {
            if (t.id().qualifiedName().equalsIgnoreCase(norm)
                    || t.id().sqlName().equalsIgnoreCase(norm)
                    || t.id().name().equalsIgnoreCase(norm)) {
                return t;
            }
        }
        return null;
    }

    private static TableDef inferTableDef(String tableName, List<String> headers, List<List<String>> sampleRows) {
        List<ColumnDef> cols = new ArrayList<>(headers.size());
        for (int c = 0; c < headers.size(); c++) {
            String h = headers.get(c);
            if (h.isBlank()) h = "col_" + (c + 1);
            boolean sawNull = false;
            boolean allInt = true, allLong = true, allDec = true, allBool = true, allDate = true, allTs = true;
            int nonNull = 0;
            int maxLen = 16;
            for (List<String> row : sampleRows) {
                String val = (c < row.size()) ? row.get(c) : null;
                if (val == null || val.isBlank() || "NULL".equalsIgnoreCase(val.trim())) {
                    sawNull = true;
                    continue;
                }
                String s = val.trim();
                nonNull++;
                if (s.length() > maxLen) maxLen = s.length();
                if (allInt) {
                    try { Integer.parseInt(s); } catch (NumberFormatException e) { allInt = false; }
                }
                if (allLong) {
                    try { Long.parseLong(s); } catch (NumberFormatException e) { allLong = false; }
                }
                if (allDec) {
                    try { new BigDecimal(s); } catch (NumberFormatException e) { allDec = false; }
                }
                if (allBool) {
                    String lo = s.toLowerCase(Locale.ROOT);
                    if (!(lo.equals("true") || lo.equals("false"))) allBool = false;
                }
                if (allDate) {
                    try { LocalDate.parse(s); } catch (DateTimeParseException e) { allDate = false; }
                }
                if (allTs) {
                    if (!looksLikeTimestamp(s)) allTs = false;
                }
            }
            LogicalType lt = LogicalType.STRING;
            if (nonNull > 0) {
                if (allBool) lt = LogicalType.BOOLEAN;
                else if (allInt) lt = LogicalType.INTEGER;
                else if (allLong) lt = LogicalType.BIGINT;
                else if (allDec) lt = LogicalType.DECIMAL;
                else if (allDate) lt = LogicalType.DATE;
                else if (allTs) lt = LogicalType.TIMESTAMP;
            }
            cols.add(ColumnDef.builder(h, lt)
                    .rawSqlType(lt.name())
                    .length(lt == LogicalType.STRING ? Math.max(64, maxLen * 2) : null)
                    .nullable(sawNull || nonNull == 0)
                    .build());
        }
        return new TableDef(TableId.of(null, tableName), cols, List.of(), List.of(), List.of(), List.of());
    }

    private static boolean looksLikeTimestamp(String s) {
        if (s.length() < 16) return false;
        try { LocalDateTime.parse(s); return true; } catch (DateTimeParseException ignored) {}
        try { LocalDateTime.parse(s, SQL_TS); return true; } catch (DateTimeParseException ignored) {}
        try { LocalDateTime.parse(s, SQL_TS_MS); return true; } catch (DateTimeParseException ignored) {}
        try { OffsetDateTime.parse(s); return true; } catch (DateTimeParseException ignored) {}
        return false;
    }

    public static String stripCsvExtension(String rawName) {
        if (rawName == null) return "table";
        Path fileName = Path.of(rawName.replace('\\', '/')).getFileName();
        if (fileName == null) return "table";
        String base = fileName.toString().trim();
        if (base.toLowerCase(Locale.ROOT).endsWith(".csv")) {
            base = base.substring(0, base.length() - 4);
        }
        return base.isBlank() ? "table" : base;
    }

    private static boolean isBlankRecord(List<String> rec) {
        for (String s : rec) {
            if (s != null && !s.isBlank()) return false;
        }
        return true;
    }

    /** Minimal RFC-4180 streaming CSV record reader supporting quoted newlines and escaped quotes. */
    static final class CsvReader {
        private final Reader in;
        private int peeked = -2;

        CsvReader(Reader in) {
            this.in = in;
        }

        private int readChar() throws IOException {
            if (peeked != -2) {
                int c = peeked;
                peeked = -2;
                return c;
            }
            return in.read();
        }

        private void unread(int c) {
            this.peeked = c;
        }

        List<String> nextRecord() throws IOException {
            int first = readChar();
            if (first == -1) return null;
            unread(first);

            List<String> fields = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            boolean inQuotes = false;

            while (true) {
                int ch = readChar();
                if (ch == -1) {
                    fields.add(cur.toString());
                    return fields;
                }
                char c = (char) ch;
                if (inQuotes) {
                    if (c == '"') {
                        int next = readChar();
                        if (next == '"') {
                            cur.append('"');
                        } else {
                            inQuotes = false;
                            if (next != -1) unread(next);
                        }
                    } else {
                        cur.append(c);
                    }
                } else {
                    if (c == '"' && cur.isEmpty()) {
                        inQuotes = true;
                    } else if (c == ',') {
                        fields.add(cur.toString());
                        cur.setLength(0);
                    } else if (c == '\r') {
                        int next = readChar();
                        if (next != '\n' && next != -1) unread(next);
                        fields.add(cur.toString());
                        return fields;
                    } else if (c == '\n') {
                        fields.add(cur.toString());
                        return fields;
                    } else {
                        cur.append(c);
                    }
                }
            }
        }
    }
}
