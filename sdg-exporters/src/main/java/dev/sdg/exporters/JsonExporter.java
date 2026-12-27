package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.core.json.JsonFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Streaming JSON / NDJSON exporter using a single reused Jackson 3 {@link JsonGenerator} per table
 * for bounded memory and minimal allocation on multi-million-row runs.
 */
public final class JsonExporter implements RowSink, AutoCloseable {

    private final Path outputDir;
    private final boolean ndjson;
    private final JsonFactory jsonFactory;

    private BufferedWriter writer;
    private JsonGenerator generator;
    private List<ColumnDef> currentCols;
    private long rowsInCurrentTable;

    public JsonExporter(Path outputDir, boolean ndjson) throws IOException {
        this.outputDir = outputDir;
        this.ndjson = ndjson;
        this.jsonFactory = JsonFactory.builder()
                .disable(StreamWriteFeature.AUTO_CLOSE_TARGET)
                .rootValueSeparator(ndjson ? "\n" : " ")
                .build();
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
            rowsInCurrentTable = 0L;
            String ext = ndjson ? ".ndjson" : ".json";
            Path file = SqlScriptExporter.resolveTableFile(outputDir, table.id(), ext);
            writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
            generator = jsonFactory.createGenerator(ObjectWriteContext.empty(), writer);
            if (!ndjson) {
                generator.writeStartArray();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (currentCols == null || generator == null) return;
        writeRowObject(generator, row);
        rowsInCurrentTable++;
    }

    private void writeRowObject(JsonGenerator gen, GeneratedRow row) {
        gen.writeStartObject();
        for (int i = 0, n = currentCols.size(); i < n; i++) {
            ColumnDef col = currentCols.get(i);
            Object val = row.get(col.name());
            gen.writeName(col.name());
            writeJsonValue(gen, val);
        }
        gen.writeEndObject();
    }

    private static void writeJsonValue(JsonGenerator gen, Object val) {
        switch (val) {
            case null -> gen.writeNull();
            case Integer iv -> gen.writeNumber(iv);
            case Long lv -> gen.writeNumber(lv);
            case BigDecimal bd -> gen.writeNumber(bd);
            case BigInteger bi -> gen.writeNumber(bi);
            case Double dv -> gen.writeNumber(dv);
            case Float fv -> gen.writeNumber(fv);
            case Short sv -> gen.writeNumber(sv);
            case Byte bv -> gen.writeNumber(bv);
            case Boolean b -> gen.writeBoolean(b);
            case byte[] bytes -> gen.writeBinary(bytes);
            case float[] fa -> {
                gen.writeStartArray();
                for (float f : fa) {
                    gen.writeNumber(f);
                }
                gen.writeEndArray();
            }
            case double[] da -> {
                gen.writeStartArray();
                for (double d : da) {
                    gen.writeNumber(d);
                }
                gen.writeEndArray();
            }
            case int[] ia -> {
                gen.writeStartArray();
                for (int v : ia) {
                    gen.writeNumber(v);
                }
                gen.writeEndArray();
            }
            case long[] la -> {
                gen.writeStartArray();
                for (long v : la) {
                    gen.writeNumber(v);
                }
                gen.writeEndArray();
            }
            case Collection<?> col -> {
                gen.writeStartArray();
                for (Object item : col) {
                    writeJsonValue(gen, item);
                }
                gen.writeEndArray();
            }
            case Map<?, ?> map -> {
                gen.writeStartObject();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    gen.writeName(String.valueOf(entry.getKey()));
                    writeJsonValue(gen, entry.getValue());
                }
                gen.writeEndObject();
            }
            default -> gen.writeString(val.toString());
        }
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        try {
            closeActive();
            currentCols = null;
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
            return new JsonExporter(outputDir, ndjson);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() throws IOException {
        closeActive();
    }

    private void closeActive() throws IOException {
        if (generator != null) {
            if (!ndjson) {
                generator.writeEndArray();
            }
            generator.flush();
            generator.close();
            generator = null;
        }
        if (writer != null) {
            if (ndjson && rowsInCurrentTable > 0L) {
                writer.write('\n');
            }
            writer.flush();
            writer.close();
            writer = null;
        }
        rowsInCurrentTable = 0L;
    }
}
