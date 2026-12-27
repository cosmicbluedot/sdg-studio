package dev.sdg.server.api;

import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.server.vending.VendingModels;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Validated Jakarta Bean Validation request DTOs for the canonical {@code /api/v1/**} API.
 */
public final class ApiV1Dtos {

    private ApiV1Dtos() {}

    public static final String SLUG_REGEX = "^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$";

    public record CreateProjectRequest(
            @NotBlank(message = "must not be blank")
            @Size(min = 1, max = 64, message = "must be between 1 and 64 characters")
            @Pattern(regexp = SLUG_REGEX, message = "must contain only letters, digits, dots, hyphens, or underscores and start with an alphanumeric character")
            String name,
            DialectId dialect,
            Long seed,
            @Min(value = 0, message = "must be >= 0")
            @Max(value = 10_000_000, message = "must be <= 10000000")
            Integer defaultRows
    ) {
        public CreateProjectRequest(String name, DialectType dialect, Long seed, Integer defaultRows) {
            this(name, dialect != null ? DialectId.from(dialect) : null, seed, defaultRows);
        }
    }

    public record RenameProjectRequest(
            @NotBlank(message = "must not be blank")
            @Size(min = 1, max = 64, message = "must be between 1 and 64 characters")
            @Pattern(regexp = SLUG_REGEX, message = "must contain only letters, digits, dots, hyphens, or underscores and start with an alphanumeric character")
            String name
    ) {}

    public record CloneProjectRequest(
            @NotBlank(message = "must not be blank")
            @Size(min = 1, max = 64, message = "must be between 1 and 64 characters")
            @Pattern(regexp = SLUG_REGEX, message = "must contain only letters, digits, dots, hyphens, or underscores and start with an alphanumeric character")
            String targetName
    ) {}

    public record CreateScenarioRequest(
            @NotBlank(message = "must not be blank")
            @Size(min = 1, max = 64, message = "must be between 1 and 64 characters")
            @Pattern(regexp = SLUG_REGEX, message = "must contain only letters, digits, dots, hyphens, or underscores")
            String slug,
            @Size(max = 128, message = "must be at most 128 characters")
            String displayName,
            @Size(max = 512, message = "must be at most 512 characters")
            String description,
            List<String> subsetTables,
            Boolean includeChildren,
            @Min(value = 1, message = "must be >= 1")
            @Max(value = 1_000, message = "must be <= 1000")
            Integer rowsPerTable,
            VendingModels.OutputFormat outputFormat,
            VendingModels.SeedMode seedMode,
            Long fixedSeed,
            @Min(value = 30, message = "must be >= 30")
            @Max(value = 86_400, message = "must be <= 86400")
            Integer defaultTtlSeconds,
            Boolean burnAfterUse,
            @Min(value = 0, message = "must be >= 0")
            @Max(value = 200, message = "must be <= 200")
            Integer poolTargetSize,
            Boolean autoReplenish
    ) {
        public VendingModels.SaveScenarioRequest toSaveRequest() {
            return new VendingModels.SaveScenarioRequest(
                    slug, displayName, description, subsetTables, includeChildren,
                    rowsPerTable, outputFormat, seedMode, fixedSeed, defaultTtlSeconds,
                    burnAfterUse, poolTargetSize, autoReplenish
            );
        }
    }

    public record CreateWebhookRequest(
            @NotBlank(message = "must not be blank")
            @Size(max = 1024, message = "must be at most 1024 characters")
            @Pattern(regexp = "^https?://.+", message = "must start with http:// or https://")
            String targetUrl,
            @NotEmpty(message = "must select at least one event")
            List<@NotBlank(message = "event must not be blank") String> events,
            @Size(min = 16, max = 128, message = "must be between 16 and 128 characters")
            String signingSecret,
            Boolean enabled
    ) {}
}
