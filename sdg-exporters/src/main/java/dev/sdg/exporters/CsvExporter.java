package dev.sdg.exporters;

import de.siegmar.fastcsv.writer.CsvWriter;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Streaming RFC-4180 CSV exporter backed by FastCSV.
 * Supports standard CSV headers as well as headerless/custom-delimiter bulk-load modes
 * (e.g. DB2 LOAD DEL or SQL Server BCP).
 */
public final class CsvExporter implements RowSink, AutoCloseable {

    private final Path outputDir;
    private final char fieldSeparator;
    private final boolean includeHeader;

    private CsvWriter activeWriter;
    private List<ColumnDef> currentCols;

    public CsvExporter(Path outputDir) throws IOException {
        this(outputDir, ',', true);
    }

    public CsvExporter(Path outputDir, char fieldSeparator, boolean includeHeader) throws IOException {
        this.outputDir = outputDir;
        this.fieldSeparator = fieldSeparator;
        this.includeHeader = includeHeader;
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
            Path file = SqlScriptExporter.resolveTableFile(outputDir, table.id(), ".csv");
            activeWriter = CsvWriter.builder()
                    .fieldSeparator(fieldSeparator)
                    .build(file, StandardCharsets.UTF_8);

            if (includeHeader) {
                String[] header = currentCols.stream().map(ColumnDef::name).toArray(String[]::new);
                activeWriter.writeRecord(header);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (activeWriter == null || currentCols == null) return;
        String[] record = new String[currentCols.size()];
        for (int i = 0; i < currentCols.size(); i++) {
            Object val = row.get(currentCols.get(i).name());
            record[i] = val == null ? "" : val.toString();
        }
        activeWriter.writeRecord(record);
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
        if (activeWriter != null) {
            activeWriter.close();
            activeWriter = null;
        }
    }
}
