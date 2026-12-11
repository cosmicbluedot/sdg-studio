package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Streaming JSON / NDJSON exporter using Jackson 3 {@link JsonGenerator} for bounded memory on 100k+ rows.
 */
public final class JsonExporter implements RowSink, AutoCloseable {

    private final Path outputDir;
    private final boolean ndjson;
    private final ObjectMapper mapper = JsonMapper.builder()
            .disable(StreamWriteFeature.AUTO_CLOSE_TARGET)
            .build();

    private BufferedWriter writer;
    private JsonGenerator generator;
    private List<ColumnDef> currentCols;

    public JsonExporter(Path outputDir, boolean ndjson) throws IOException {
        this.outputDir = outputDir;
        this.ndjson = ndjson;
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
            String ext = ndjson ? ".ndjson" : ".json";
            Path file = SqlScriptExporter.resolveTableFile(outputDir, table.id(), ext);
            writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
            if (!ndjson) {
                generator = mapper.createGenerator(writer);
                generator.writeStartArray();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (currentCols == null || writer == null) return;
        try {
            if (ndjson) {
                try (JsonGenerator lineGen = mapper.createGenerator(writer)) {
                    writeRowObject(lineGen, row);
                }
                writer.write('\n');
            } else {
                writeRowObject(generator, row);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void writeRowObject(JsonGenerator gen, GeneratedRow row) {
        gen.writeStartObject();
        for (ColumnDef col : currentCols) {
            Object val = row.get(col.name());
            gen.writeName(col.name());
            if (val == null) {
                gen.writeNull();
            } else if (val instanceof Integer i) {
                gen.writeNumber(i);
            } else if (val instanceof Long l) {
                gen.writeNumber(l);
            } else if (val instanceof BigDecimal bd) {
                gen.writeNumber(bd);
            } else if (val instanceof Double d) {
                gen.writeNumber(d);
            } else if (val instanceof Boolean b) {
                gen.writeBoolean(b);
            } else {
                gen.writeString(val.toString());
            }
        }
        gen.writeEndObject();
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
    public void close() throws IOException {
        closeActive();
    }

    private void closeActive() throws IOException {
        if (generator != null) {
            generator.writeEndArray();
            generator.close();
            generator = null;
        }
        if (writer != null) {
            writer.flush();
            writer.close();
            writer = null;
        }
    }
}
