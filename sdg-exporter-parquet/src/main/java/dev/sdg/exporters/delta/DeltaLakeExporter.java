package dev.sdg.exporters.delta;

import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.security.s3.S3MultipartClient;
import dev.sdg.exporters.delta.DeltaActionModels.FileStats;
import dev.sdg.exporters.parquet.ParquetExporter;
import dev.sdg.exporters.parquet.ParquetExporter.ParquetTypeMode;
import dev.sdg.exporters.parquet.S3MultipartOutputFile;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.io.OutputFile;
import org.apache.parquet.io.PositionOutputStream;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure-Java Delta Lake {@link RowSink} writing Parquet data files under
 * {@code <output>/<table_dir>/part-00000-<uuid>.parquet} and version-0 transaction logs under
 * {@code <output>/<table_dir>/_delta_log/00000000000000000000.json} without Hadoop runtime.
 */
public final class DeltaLakeExporter implements RowSink, AutoCloseable {

    private final Path outputDir;
    private final S3MultipartClient s3Client;
    private final String s3Prefix;
    private final int s3PartSizeBytes;
    private final CompressionCodecName compressionCodec;
    private final ParquetTypeMode typeMode;
    private final ChaosConfig chaosConfig;

    private TableDef activeTable;
    private ParquetWriter<GeneratedRow> activeWriter;
    private CountingOutputFile activeOutFile;
    private String activePartFileName;
    private Path activeTableDir;
    private String activeTablePrefix;
    private StatsAccumulator activeStats;

    public DeltaLakeExporter(Path outputDir) throws IOException {
        this(outputDir, CompressionCodecName.SNAPPY, ParquetTypeMode.NATIVE_LOGICAL, null);
    }

    public DeltaLakeExporter(Path outputDir, CompressionCodecName compressionCodec, ParquetTypeMode typeMode)
            throws IOException {
        this(outputDir, compressionCodec, typeMode, null);
    }

    public DeltaLakeExporter(
            Path outputDir,
            CompressionCodecName compressionCodec,
            ParquetTypeMode typeMode,
            ChaosConfig chaosConfig
    ) throws IOException {
        this.outputDir = Objects.requireNonNull(outputDir, "outputDir must not be null");
        this.s3Client = null;
        this.s3Prefix = "";
        this.s3PartSizeBytes = S3MultipartClient.DEFAULT_PART_SIZE_BYTES;
        this.compressionCodec = compressionCodec != null ? compressionCodec : CompressionCodecName.SNAPPY;
        this.typeMode = typeMode != null ? typeMode : ParquetTypeMode.NATIVE_LOGICAL;
        this.chaosConfig = chaosConfig;
        Files.createDirectories(outputDir);
    }

    public DeltaLakeExporter(S3MultipartClient s3Client, String s3Prefix) {
        this(s3Client, s3Prefix, S3MultipartClient.DEFAULT_PART_SIZE_BYTES,
                CompressionCodecName.SNAPPY, ParquetTypeMode.NATIVE_LOGICAL, null);
    }

    public DeltaLakeExporter(
            S3MultipartClient s3Client,
            String s3Prefix,
            CompressionCodecName compressionCodec,
            ParquetTypeMode typeMode,
            ChaosConfig chaosConfig
    ) {
        this(s3Client, s3Prefix, S3MultipartClient.DEFAULT_PART_SIZE_BYTES, compressionCodec, typeMode, chaosConfig);
    }

    public DeltaLakeExporter(
            S3MultipartClient s3Client,
            String s3Prefix,
            int s3PartSizeBytes,
            CompressionCodecName compressionCodec,
            ParquetTypeMode typeMode,
            ChaosConfig chaosConfig
    ) {
        this.outputDir = null;
        this.s3Client = Objects.requireNonNull(s3Client, "s3Client must not be null");
        this.s3Prefix = trimSlashes(s3Prefix);
        if (s3PartSizeBytes < S3MultipartClient.MIN_PART_SIZE_BYTES) {
            throw new IllegalArgumentException(
                    "s3PartSizeBytes must be at least " + S3MultipartClient.MIN_PART_SIZE_BYTES);
        }
        this.s3PartSizeBytes = s3PartSizeBytes;
        this.compressionCodec = compressionCodec != null ? compressionCodec : CompressionCodecName.SNAPPY;
        this.typeMode = typeMode != null ? typeMode : ParquetTypeMode.NATIVE_LOGICAL;
        this.chaosConfig = chaosConfig;
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) {
            return;
        }
        try {
            finishActiveTable();
            this.activeTable = table;
            this.activePartFileName = "part-00000-" + UUID.randomUUID() + ".parquet";
            this.activeStats = new StatsAccumulator(table.generatableColumns());

            OutputFile rawOutFile;
            if (s3Client != null) {
                this.activeTablePrefix = resolveS3TablePrefix(table);
                String partKey = activeTablePrefix + "/" + activePartFileName;
                rawOutFile = new S3MultipartOutputFile(s3Client, partKey, s3PartSizeBytes);
            } else {
                this.activeTableDir = resolveLocalTableDir(table);
                Files.createDirectories(activeTableDir);
                rawOutFile = new LocalOutputFile(activeTableDir.resolve(activePartFileName));
            }
            this.activeOutFile = new CountingOutputFile(rawOutFile);
            this.activeWriter = ParquetExporter.openWriter(
                    activeOutFile, table, compressionCodec, typeMode, chaosConfig);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (activeWriter == null) {
            return;
        }
        try {
            activeWriter.write(row);
            activeStats.observe(row);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        try {
            finishActiveTable();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public boolean supportsParallelComponents() {
        return true;
    }

    @Override
    public RowSink forkForComponent(int componentIndex) {
        if (s3Client != null) {
            return new DeltaLakeExporter(s3Client, s3Prefix, s3PartSizeBytes, compressionCodec, typeMode, chaosConfig);
        }
        try {
            return new DeltaLakeExporter(outputDir, compressionCodec, typeMode, chaosConfig);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() throws IOException {
        finishActiveTable();
    }

    private void finishActiveTable() throws IOException {
        if (activeWriter == null) {
            return;
        }
        try {
            activeWriter.close();
        } finally {
            activeWriter = null;
        }
        long modTime = System.currentTimeMillis();
        long sizeBytes = activeOutFile.bytesWritten();
        DeltaLogWriter.AddEntry addEntry = new DeltaLogWriter.AddEntry(
                activePartFileName, sizeBytes, modTime, activeStats.build());
        if (s3Client != null) {
            DeltaLogWriter.writeInitialCommit(
                    s3Client, activeTablePrefix, activeTable, typeMode, List.of(addEntry), modTime);
        } else {
            DeltaLogWriter.writeInitialCommit(
                    activeTableDir, activeTable, typeMode, List.of(addEntry), modTime);
        }
        activeTable = null;
        activeOutFile = null;
        activePartFileName = null;
        activeTableDir = null;
        activeTablePrefix = null;
        activeStats = null;
    }

    private Path resolveLocalTableDir(TableDef table) {
        String tableSegment = sanitizePathSegment(table.id().sqlName());
        if (table.id().dataSource() != null) {
            return outputDir.resolve(sanitizePathSegment(table.id().dataSource())).resolve(tableSegment);
        }
        return outputDir.resolve(tableSegment);
    }

    private String resolveS3TablePrefix(TableDef table) {
        String tableSegment = sanitizePathSegment(table.id().sqlName());
        String rel = table.id().dataSource() != null
                ? sanitizePathSegment(table.id().dataSource()) + "/" + tableSegment
                : tableSegment;
        return s3Prefix.isEmpty() ? rel : s3Prefix + "/" + rel;
    }

    private static String sanitizePathSegment(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            sb.append(ok ? c : '_');
        }
        return sb.toString();
    }

    private static String trimSlashes(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        while (t.startsWith("/")) t = t.substring(1);
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }

    private static final class StatsAccumulator {
        private final List<ColumnDef> cols;
        private final long[] nullCounts;
        private final Comparable<?>[] mins;
        private final Comparable<?>[] maxs;
        private long numRecords;

        StatsAccumulator(List<ColumnDef> cols) {
            this.cols = cols;
            this.nullCounts = new long[cols.size()];
            this.mins = new Comparable<?>[cols.size()];
            this.maxs = new Comparable<?>[cols.size()];
        }

        @SuppressWarnings("unchecked")
        void observe(GeneratedRow row) {
            numRecords++;
            for (int i = 0; i < cols.size(); i++) {
                ColumnDef col = cols.get(i);
                Object v = row.get(col.name());
                if (v == null) {
                    nullCounts[i]++;
                    continue;
                }
                if (isStatsComparable(col) && v instanceof Comparable<?> c) {
                    try {
                        Comparable<Object> comp = (Comparable<Object>) c;
                        if (mins[i] == null || comp.compareTo(mins[i]) < 0) {
                            mins[i] = comp;
                        }
                        if (maxs[i] == null || comp.compareTo(maxs[i]) > 0) {
                            maxs[i] = comp;
                        }
                    } catch (ClassCastException ignored) {
                    }
                }
            }
        }

        FileStats build() {
            Map<String, Object> minMap = new LinkedHashMap<>();
            Map<String, Object> maxMap = new LinkedHashMap<>();
            Map<String, Long> nullMap = new LinkedHashMap<>();
            for (int i = 0; i < cols.size(); i++) {
                String name = ParquetExporter.sanitizeFieldName(cols.get(i).name());
                nullMap.put(name, nullCounts[i]);
                if (mins[i] != null) {
                    minMap.put(name, formatStatValue(mins[i]));
                }
                if (maxs[i] != null) {
                    maxMap.put(name, formatStatValue(maxs[i]));
                }
            }
            return new FileStats(numRecords, minMap, maxMap, nullMap);
        }

        private static boolean isStatsComparable(ColumnDef col) {
            LogicalType lt = col.logicalType();
            return lt == LogicalType.INTEGER || lt == LogicalType.BIGINT
                    || lt == LogicalType.DOUBLE || lt == LogicalType.DECIMAL
                    || lt == LogicalType.DATE || lt == LogicalType.TIMESTAMP
                    || lt == LogicalType.STRING || lt == LogicalType.CHAR;
        }

        private static Object formatStatValue(Comparable<?> c) {
            if (c instanceof BigDecimal bd) {
                return bd.toPlainString();
            }
            if (c instanceof Number) {
                return c;
            }
            String s = c.toString();
            return s.length() > 32 ? s.substring(0, 32) : s;
        }
    }

    private static final class CountingOutputFile implements OutputFile {
        private final OutputFile delegate;
        private long bytesWritten;

        CountingOutputFile(OutputFile delegate) {
            this.delegate = delegate;
        }

        long bytesWritten() {
            return bytesWritten;
        }

        @Override
        public PositionOutputStream create(long blockSizeHint) throws IOException {
            return wrap(delegate.create(blockSizeHint));
        }

        @Override
        public PositionOutputStream createOrOverwrite(long blockSizeHint) throws IOException {
            return wrap(delegate.createOrOverwrite(blockSizeHint));
        }

        @Override
        public boolean supportsBlockSize() {
            return delegate.supportsBlockSize();
        }

        @Override
        public long defaultBlockSize() {
            return delegate.defaultBlockSize();
        }

        @Override
        public String getPath() {
            return delegate.getPath();
        }

        private PositionOutputStream wrap(PositionOutputStream out) {
            return new PositionOutputStream() {
                @Override
                public long getPos() throws IOException {
                    return out.getPos();
                }

                @Override
                public void write(int b) throws IOException {
                    out.write(b);
                    bytesWritten++;
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    out.write(b, off, len);
                    bytesWritten += len;
                }

                @Override
                public void flush() throws IOException {
                    out.flush();
                }

                @Override
                public void close() throws IOException {
                    try {
                        bytesWritten = Math.max(bytesWritten, out.getPos());
                    } catch (IOException ignored) {
                    }
                    out.close();
                }
            };
        }
    }
}
