package dev.sdg.exporters.delta;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/**
 * Pure-Jackson-3 Delta Lake transaction log action models matching the Delta Transaction Log Protocol.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class DeltaActionModels {

    private DeltaActionModels() {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CommitInfoAction(CommitInfo commitInfo) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CommitInfo(
            long timestamp,
            String operation,
            Map<String, String> operationParameters,
            boolean isBlindAppend,
            String engineInfo
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProtocolAction(Protocol protocol) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Protocol(int minReaderVersion, int minWriterVersion) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MetaDataAction(MetaData metaData) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MetaData(
            String id,
            String name,
            Format format,
            String schemaString,
            List<String> partitionColumns,
            Map<String, String> configuration,
            long createdTime
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Format(String provider, Map<String, String> options) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AddAction(AddFile add) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AddFile(
            String path,
            Map<String, String> partitionValues,
            long size,
            long modificationTime,
            boolean dataChange,
            String stats
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FileStats(
            long numRecords,
            Map<String, Object> minValues,
            Map<String, Object> maxValues,
            Map<String, Long> nullCount
    ) {}
}
