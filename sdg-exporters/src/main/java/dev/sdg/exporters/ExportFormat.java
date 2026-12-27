package dev.sdg.exporters;

/**
 * Supported data delivery/export formats.
 */
public enum ExportFormat {
    JDBC,
    SQL,
    CSV,
    JSON,
    NDJSON,
    PARQUET,
    DELTA,
    CDC_DEBEZIUM,
    DOCUMENT_NDJSON,
    ELASTICSEARCH_BULK
}
