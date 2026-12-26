package dev.sdg.exporters.parquet;

import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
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

    private final Path outputDir;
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
        this.compressionCodec = compressionCodec != null ? compressionCodec : CompressionCodecName.UNCOMPRESSED;
        this.typeMode = typeMode != null ? typeMode : ParquetTypeMode.STRING_COMPAT;
        this.chaosConfig = chaosConfig;
        Files.createDirectories(outputDir);
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) {
            return;
        }
        try {
            closeActive();
            List<ColumnDef> cols = table.generatableColumns();
            Path outFile = resolveOutputFile(table);
            boolean downgradeTemporal = isBadDateChaosActive(chaosConfig, table);
            GeneratedRowWriteSupport writeSupport = new GeneratedRowWriteSupport(
                    table, cols, typeMode, downgradeTemporal);

            activeWriter = new DirectWriterBuilder(new LocalOutputFile(outFile), writeSupport)
                    .withConf(new PlainParquetConfiguration())
                    .withCodecFactory(PureJavaCodecFactory.INSTANCE)
                    .withCompressionCodec(compressionCodec)
                    .withWriteMode(ParquetFileWriter.Mode.OVERWRITE)
                    .build();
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
