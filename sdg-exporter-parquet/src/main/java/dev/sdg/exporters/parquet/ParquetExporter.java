package dev.sdg.exporters.parquet;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import org.apache.avro.Schema;
import org.apache.avro.SchemaBuilder;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetFileWriter;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalOutputFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Streaming Apache Parquet writer using pure Java NIO ({@link LocalOutputFile} +
 * {@link PlainParquetConfiguration}), avoiding Hadoop UGI/SecurityManager calls so it runs
 * cleanly on Java 25.
 */
public final class ParquetExporter implements RowSink, AutoCloseable {

    private final Path outputDir;

    private ParquetWriter<GenericRecord> activeWriter;
    private Schema currentAvroSchema;
    private List<ColumnDef> currentCols;

    public ParquetExporter(Path outputDir) throws IOException {
        this.outputDir = outputDir;
        Files.createDirectories(outputDir);
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) {
            currentCols = null;
            return;
        }
        try {
            closeActive();
            currentCols = table.generatableColumns();
            currentAvroSchema = buildAvroSchema(table, currentCols);
            Path outFile;
            if (table.id().dataSource() != null) {
                Path dsDir = outputDir.resolve(table.id().dataSource().replaceAll("[^A-Za-z0-9._-]", "_"));
                Files.createDirectories(dsDir);
                outFile = dsDir.resolve(table.id().sqlName().replaceAll("[^A-Za-z0-9._-]", "_") + ".parquet");
            } else {
                outFile = outputDir.resolve(table.id().sqlName().replaceAll("[^A-Za-z0-9._-]", "_") + ".parquet");
            }

            activeWriter = AvroParquetWriter.<GenericRecord>builder(new LocalOutputFile(outFile))
                    .withSchema(currentAvroSchema)
                    .withDataModel(GenericData.get())
                    .withConf(new PlainParquetConfiguration())
                    .withCompressionCodec(CompressionCodecName.UNCOMPRESSED)
                    .withWriteMode(ParquetFileWriter.Mode.OVERWRITE)
                    .build();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (activeWriter == null || currentCols == null) return;
        GenericRecord record = new GenericData.Record(currentAvroSchema);
        for (ColumnDef col : currentCols) {
            Object val = row.get(col.name());
            record.put(sanitizeAvroName(col.name()), toAvroValue(val, col.logicalType()));
        }
        try {
            activeWriter.write(record);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        try {
            closeActive();
            currentCols = null;
            currentAvroSchema = null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() throws IOException {
        closeActive();
    }

    private void closeActive() throws IOException {
        if (activeWriter != null) {
            activeWriter.close();
            activeWriter = null;
        }
    }

    private static Schema buildAvroSchema(TableDef table, List<ColumnDef> cols) {
        SchemaBuilder.FieldAssembler<Schema> fields = SchemaBuilder
                .record(sanitizeAvroName(table.id().name()))
                .namespace("dev.sdg.parquet")
                .fields();

        for (ColumnDef col : cols) {
            String fieldName = sanitizeAvroName(col.name());
            Schema baseType = switch (col.logicalType()) {
                case INTEGER -> Schema.create(Schema.Type.INT);
                case BIGINT -> Schema.create(Schema.Type.LONG);
                case DOUBLE -> Schema.create(Schema.Type.DOUBLE);
                case BOOLEAN -> Schema.create(Schema.Type.BOOLEAN);
                case BINARY -> Schema.create(Schema.Type.BYTES);
                default -> Schema.create(Schema.Type.STRING);
            };
            Schema nullableType = Schema.createUnion(List.of(Schema.create(Schema.Type.NULL), baseType));
            fields.name(fieldName).type(nullableType).withDefault(null);
        }
        return fields.endRecord();
    }

    private static Object toAvroValue(Object val, LogicalType type) {
        if (val == null) return null;
        return switch (type) {
            case INTEGER -> val instanceof Number n ? n.intValue() : Integer.parseInt(val.toString());
            case BIGINT -> val instanceof Number n ? n.longValue() : Long.parseLong(val.toString());
            case DOUBLE -> val instanceof Number n ? n.doubleValue() : Double.parseDouble(val.toString());
            case BOOLEAN -> val instanceof Boolean b ? b : Boolean.parseBoolean(val.toString());
            case BINARY -> val instanceof byte[] bytes ? ByteBuffer.wrap(bytes) : ByteBuffer.wrap(val.toString().getBytes());
            case DECIMAL -> val instanceof BigDecimal bd ? bd.toPlainString() : val.toString();
            default -> val.toString();
        };
    }

    private static String sanitizeAvroName(String raw) {
        String cleaned = raw.replaceAll("[^A-Za-z0-9_]", "_");
        if (cleaned.isEmpty() || Character.isDigit(cleaned.charAt(0))) {
            return "_" + cleaned;
        }
        return cleaned;
    }
}
