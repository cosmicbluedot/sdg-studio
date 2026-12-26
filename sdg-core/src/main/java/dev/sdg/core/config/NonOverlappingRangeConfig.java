package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * Constructive non-overlapping date/timestamp interval scheduling rule per parent/partition.
 * <p>
 * Solves hotel/room/doctor bookings (no double-booking), pricing rate windows, subscription contract
 * periods, shift schedules, and capacity-limited resource reservations ({@code maxConcurrent >= 1})
 * in a single {@code O(N log k)} pass with zero overlaps.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class NonOverlappingRangeConfig {

    private String name;
    private String parentTable;
    private List<String> partitionColumns = new ArrayList<>();
    private String startColumn;
    private String endColumn;
    private String anchorDateExpression;
    private String maxEndDateExpression;
    private Integer minDurationDays;
    private Integer maxDurationDays;
    private Integer minGapDays;
    private Integer maxGapDays;
    private Boolean contiguous;
    private Boolean businessDaysOnly;
    private Integer maxConcurrent;
    private List<String> blackoutDates = new ArrayList<>();

    public NonOverlappingRangeConfig() {}

    public static NonOverlappingRangeConfig of(
            String name,
            String startColumn,
            String endColumn,
            int minDurationDays,
            int maxDurationDays,
            int minGapDays,
            int maxGapDays
    ) {
        NonOverlappingRangeConfig c = new NonOverlappingRangeConfig();
        c.name = name;
        c.startColumn = startColumn;
        c.endColumn = endColumn;
        c.minDurationDays = minDurationDays;
        c.maxDurationDays = maxDurationDays;
        c.minGapDays = minGapDays;
        c.maxGapDays = maxGapDays;
        return c;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getParentTable() { return parentTable; }
    public void setParentTable(String parentTable) { this.parentTable = parentTable; }

    public List<String> getPartitionColumns() { return partitionColumns == null ? List.of() : partitionColumns; }
    public void setPartitionColumns(List<String> partitionColumns) {
        this.partitionColumns = partitionColumns == null ? new ArrayList<>() : new ArrayList<>(partitionColumns);
    }

    public String getStartColumn() { return startColumn; }
    public void setStartColumn(String startColumn) { this.startColumn = startColumn; }

    public String getEndColumn() { return endColumn; }
    public void setEndColumn(String endColumn) { this.endColumn = endColumn; }

    public String getAnchorDateExpression() { return anchorDateExpression; }
    public void setAnchorDateExpression(String anchorDateExpression) { this.anchorDateExpression = anchorDateExpression; }

    public String getMaxEndDateExpression() { return maxEndDateExpression; }
    public void setMaxEndDateExpression(String maxEndDateExpression) { this.maxEndDateExpression = maxEndDateExpression; }

    public int getMinDurationDays() { return minDurationDays == null ? 1 : Math.max(0, minDurationDays); }
    public void setMinDurationDays(Integer minDurationDays) { this.minDurationDays = minDurationDays; }

    public int getMaxDurationDays() { return maxDurationDays == null ? Math.max(getMinDurationDays(), 30) : Math.max(getMinDurationDays(), maxDurationDays); }
    public void setMaxDurationDays(Integer maxDurationDays) { this.maxDurationDays = maxDurationDays; }

    public int getMinGapDays() { return minGapDays == null ? 1 : Math.max(0, minGapDays); }
    public void setMinGapDays(Integer minGapDays) { this.minGapDays = minGapDays; }

    public int getMaxGapDays() { return maxGapDays == null ? Math.max(getMinGapDays(), 14) : Math.max(getMinGapDays(), maxGapDays); }
    public void setMaxGapDays(Integer maxGapDays) { this.maxGapDays = maxGapDays; }

    public Boolean getContiguous() { return contiguous; }
    public boolean isContiguous() { return Boolean.TRUE.equals(contiguous); }
    public void setContiguous(Boolean contiguous) { this.contiguous = contiguous; }

    public Boolean getBusinessDaysOnly() { return businessDaysOnly; }
    public boolean isBusinessDaysOnly() { return Boolean.TRUE.equals(businessDaysOnly); }
    public void setBusinessDaysOnly(Boolean businessDaysOnly) { this.businessDaysOnly = businessDaysOnly; }

    public int getMaxConcurrent() { return maxConcurrent == null ? 1 : Math.max(1, maxConcurrent); }
    public void setMaxConcurrent(Integer maxConcurrent) { this.maxConcurrent = maxConcurrent; }

    public List<String> getBlackoutDates() { return blackoutDates == null ? List.of() : blackoutDates; }
    public void setBlackoutDates(List<String> blackoutDates) {
        this.blackoutDates = blackoutDates == null ? new ArrayList<>() : new ArrayList<>(blackoutDates);
    }
}
