package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * Project-wide business holiday calendar merged with weekday checks whenever
 * {@code businessDaysOnly: true} is active on columns, seasonal curves, lifecycles,
 * state machines, or non-overlapping schedules.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class HolidayCalendarConfig {

    public enum HolidayPreset {
        NONE,
        NYSE,
        TARGET2,
        US_FEDERAL,
        UK_BANK
    }

    private List<HolidayPreset> presets = new ArrayList<>();
    private List<String> customDates = new ArrayList<>();
    private List<String> excludeDates = new ArrayList<>();

    public List<HolidayPreset> getPresets() {
        return presets == null ? List.of() : presets;
    }

    public void setPresets(List<HolidayPreset> presets) {
        this.presets = presets == null ? new ArrayList<>() : new ArrayList<>(presets);
    }

    public List<String> getCustomDates() {
        return customDates == null ? List.of() : customDates;
    }

    public void setCustomDates(List<String> customDates) {
        this.customDates = customDates == null ? new ArrayList<>() : new ArrayList<>(customDates);
    }

    public List<String> getExcludeDates() {
        return excludeDates == null ? List.of() : excludeDates;
    }

    public void setExcludeDates(List<String> excludeDates) {
        this.excludeDates = excludeDates == null ? new ArrayList<>() : new ArrayList<>(excludeDates);
    }
}
