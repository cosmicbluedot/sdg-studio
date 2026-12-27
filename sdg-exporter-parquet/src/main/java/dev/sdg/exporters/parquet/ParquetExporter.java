package dev.sdg.exporters.parquet;

import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.security.s3.S3MultipartClient;
import org.apache.hadoop.conf.Configuration;
import org.apache.parquet.conf.ParquetConfiguration;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetFileWriter;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.api.WriteSupport;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.io.OutputFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Zero-Avro streaming Apache Parquet writer using direct {@link GeneratedRowWriteSupport} over
 * pure Java NIO ({@link LocalOutputFile} + {@link PlainParquetConfiguration}), avoiding both
 * Hadoop UGI/SecurityManager calls and per-row Avro {@code GenericData.Record} allocations.
 */
public final class ParquetExporter implements RowSink, AutoCloseable {

    /**
     * Controls how {@code DECIMAL}, {@code DATE}, {@code TIME}, and {@code TIMESTAMP} columns are
     * encoded in Parquet metadata.
     */
    public enum ParquetTypeMode {
        /** Preserves legacy Avro-compatible {@code STRING} encoding for decimal/date/time/timestamp columns. */
        STRING_COMPAT,
        /** Emits native Parquet logical types ({@code DECIMAL(p,s)}, {@code DATE}, {@code TIME}, {@code TIMESTAMP}) for Snowflake/BigQuery/DuckDB/Spark. */
        NATIVE_LOGICAL
    }

    public record S3Target(String bucket, String keyPrefix) {}

    private final Path outputDir;
    private final S3MultipartClient s3Client;
    private final String s3Prefix;
    private final int s3PartSizeBytes;
    private final CompressionCodecName compressionCodec;
    private final ParquetTypeMode typeMode;
    private final ChaosConfig chaosConfig;

    private ParquetWriter<GeneratedRow> activeWriter;

    public ParquetExporter(Path outputDir) throws IOException {
        this(outputDir, CompressionCodecName.UNCOMPRESSED, ParquetTypeMode.STRING_COMPAT, null);
    }

    public ParquetExporter(Path outputDir, CompressionCodecName compressionCodec, ParquetTypeMode typeMode)
            throws IOException {
        this(outputDir, compressionCodec, typeMode, null);
    }

    public ParquetExporter(
            Path outputDir,
            CompressionCodecName compressionCodec,
            ParquetTypeMode typeMode,
            ChaosConfig chaosConfig
    ) throws IOException {
        this.outputDir = Objects.requireNonNull(outputDir, "outputDir must not be null");
        this.s3Client = null;
        this.s3Prefix = "";
        this.s3PartSizeBytes = S3MultipartClient.DEFAULT_PART_SIZE_BYTES;
        this.compressionCodec = compressionCodec != null ? compressionCodec : CompressionCodecName.UNCOMPRESSED;
        this.typeMode = typeMode != null ? typeMode : ParquetTypeMode.STRING_COMPAT;
        this.chaosConfig = chaosConfig;
        Files.createDirectories(outputDir);
    }

    public ParquetExporter(S3MultipartClient s3Client, String s3Prefix) {
        this(s3Client, s3Prefix, S3MultipartClient.DEFAULT_PART_SIZE_BYTES,
                CompressionCodecName.UNCOMPRESSED, ParquetTypeMode.STRING_COMPAT, null);
    }

    public ParquetExporter(
            S3MultipartClient s3Client,
            String s3Prefix,
            CompressionCodecName compressionCodec,
            ParquetTypeMode typeMode,
            ChaosConfig chaosConfig
    ) {
        this(s3Client, s3Prefix, S3MultipartClient.DEFAULT_PART_SIZE_BYTES, compressionCodec, typeMode, chaosConfig);
    }

    public ParquetExporter(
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
        this.compressionCodec = compressionCodec != null ? compressionCodec : CompressionCodecName.UNCOMPRESSED;
        this.typeMode = typeMode != null ? typeMode : ParquetTypeMode.STRING_COMPAT;
        this.chaosConfig = chaosConfig;
    }

    public static S3Target parseS3Uri(String s3Uri) {
        if (s3Uri == null || !s3Uri.trim().startsWith("s3://")) {
            throw new IllegalArgumentException("Expected s3://<bucket>[/<prefix>] URI.");
        }
        URI uri = URI.create(s3Uri.trim());
        String bucket = uri.getHost();
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("S3 URI must specify a bucket: " + s3Uri);
        }
        return new S3Target(bucket.trim(), trimSlashes(uri.getPath()));
    }

    public static ParquetWriter<GeneratedRow> openWriter(
            OutputFile outFile,
            TableDef table,
            CompressionCodecName compressionCodec,
            ParquetTypeMode typeMode,
            ChaosConfig chaosConfig
    ) throws IOException {
        List<ColumnDef> cols = table.generatableColumns();
        boolean downgradeTemporal = isBadDateChaosActive(chaosConfig, table);
        GeneratedRowWriteSupport writeSupport = new GeneratedRowWriteSupport(
                table, cols, typeMode != null ? typeMode : ParquetTypeMode.STRING_COMPAT, downgradeTemporal);
        return new DirectWriterBuilder(outFile, writeSupport)
                .withConf(new PlainParquetConfiguration())
                .withCodecFactory(PureJavaCodecFactory.INSTANCE)
                .withCompressionCodec(compressionCodec != null ? compressionCodec : CompressionCodecName.UNCOMPRESSED)
                .withWriteMode(ParquetFileWriter.Mode.OVERWRITE)
                .build();
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) {
            return;
        }
        try {
            closeActive();
            OutputFile outFile = s3Client != null
                    ? new S3MultipartOutputFile(s3Client, resolveS3Key(table), s3PartSizeBytes)
                    : new LocalOutputFile(resolveOutputFile(table));
            activeWriter = openWriter(outFile, table, compressionCodec, typeMode, chaosConfig);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (activeWriter == null) return;
        try {
            activeWriter.write(row);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        try {
            closeActive();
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
            return new ParquetExporter(s3Client, s3Prefix, s3PartSizeBytes, compressionCodec, typeMode, chaosConfig);
        }
        try {
            return new ParquetExporter(outputDir, compressionCodec, typeMode, chaosConfig);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static boolean isBadDateChaosActive(ChaosConfig chaos, TableDef table) {
        if (chaos == null || !chaos.isEnabled() || chaos.getRate() <= 0.0) {
            return false;
        }
        List<ChaosConfig.ChaosMode> modes = chaos.getModes();
        if (!modes.isEmpty() && !modes.contains(ChaosConfig.ChaosMode.BAD_DATE_FORMAT)) {
            return false;
        }
        List<String> targets = chaos.getTargetTables();
        if (targets.isEmpty() || table == null) {
            return true;
        }
        String qName = table.id().qualifiedName();
        String sName = table.id().sqlName();
        String bName = table.id().name();
        return targets.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .anyMatch(t -> t.equalsIgnoreCase(qName) || t.equalsIgnoreCase(sName) || t.equalsIgnoreCase(bName));
    }

    @Override
    public void close() throws IOException {
        closeActive();
    }

    private String resolveS3Key(TableDef table) {
        String fileName = sanitizePathSegment(table.id().sqlName()) + ".parquet";
        String rel = table.id().dataSource() != null
                ? sanitizePathSegment(table.id().dataSource()) + "/" + fileName
                : fileName;
        return s3Prefix.isEmpty() ? rel : s3Prefix + "/" + rel;
    }

    private static String trimSlashes(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        while (t.startsWith("/")) t = t.substring(1);
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }

    private Path resolveOutputFile(TableDef table) throws IOException {
        String fileName = sanitizePathSegment(table.id().sqlName()) + ".parquet";
        if (table.id().dataSource() != null) {
            Path dsDir = outputDir.resolve(sanitizePathSegment(table.id().dataSource()));
            Files.createDirectories(dsDir);
            return dsDir.resolve(fileName);
        }
        return outputDir.resolve(fileName);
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

    public static String sanitizeFieldName(String raw) {
        return GeneratedRowWriteSupport.sanitizeFieldName(raw);
    }

    private void closeActive() throws IOException {
        if (activeWriter != null) {
            activeWriter.close();
            activeWriter = null;
        }
    }

    private static final class DirectWriterBuilder extends ParquetWriter.Builder<GeneratedRow, DirectWriterBuilder> {
        private final GeneratedRowWriteSupport writeSupport;

        private DirectWriterBuilder(OutputFile file, GeneratedRowWriteSupport writeSupport) {
            super(file);
            this.writeSupport = writeSupport;
        }

        @Override
        protected DirectWriterBuilder self() {
            return this;
        }

        @Override
        protected WriteSupport<GeneratedRow> getWriteSupport(Configuration conf) {
            return writeSupport;
        }

        @Override
        protected WriteSupport<GeneratedRow> getWriteSupport(ParquetConfiguration conf) {
            return writeSupport;
        }
    }
}
