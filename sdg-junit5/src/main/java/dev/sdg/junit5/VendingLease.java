package dev.sdg.junit5;

import java.util.List;
import java.util.Map;

/**
 * Active dataset slice or server lease injected into a JUnit 5 test method by {@link SdgSliceExtension}.
 */
public record VendingLease(
        String leaseId,
        String project,
        String scenarioSlug,
        long seed,
        boolean servedFromPool,
        String format,
        boolean qualityPassed,
        boolean truncated,
        Map<String, List<String>> columns,
        Map<String, List<Map<String, Object>>> tables,
        Map<String, Integer> rowCounts,
        String formattedText,
        Map<String, String> formattedFiles
) {
    public VendingLease {
        columns = columns == null ? Map.of() : Map.copyOf(columns);
        tables = tables == null ? Map.of() : Map.copyOf(tables);
        rowCounts = rowCounts == null ? Map.of() : Map.copyOf(rowCounts);
        formattedFiles = formattedFiles == null ? Map.of() : Map.copyOf(formattedFiles);
    }

    /** Returns {@code true} when this slice was generated in-process via {@code LocalSliceVendor}. */
    public boolean isLocal() {
        return leaseId != null && leaseId.startsWith("local-");
    }

    /** Converts this lease into a {@link SdgSliceData} view. */
    public SdgSliceData toSliceData() {
        return SdgSliceData.fromLease(this);
    }
}
