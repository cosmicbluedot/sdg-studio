package dev.sdg.server.api;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ValidationIssue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Request and response DTOs for the {@code /api/v1/packs} and
 * {@code /api/v1/projects/{project}/packs/apply} endpoints.
 */
public final class DomainPackDtos {

    private DomainPackDtos() {}

    public record PackSummary(
            String id,
            String slug,
            String name,
            String domain,
            String description,
            List<String> highlights,
            List<String> tables,
            List<String> holidayPresets,
            int ruleCount
    ) {}

    public record PackCatalogResponse(List<PackSummary> packs) {}

    public record ApplyPackRequest(
            @NotBlank(message = "must not be blank")
            @Size(max = 64, message = "must be at most 64 characters")
            String packId,
            Boolean overwriteExisting,
            Boolean save,
            Integer expectedVersion,
            ProjectConfig draftConfig
    ) {}

    public record ApplyPackResponse(
            String packId,
            String packName,
            int tablesUpdated,
            int rulesAdded,
            int rulesOverwritten,
            List<String> appliedSummaries,
            boolean saved,
            Integer version,
            ProjectConfig config,
            List<ValidationIssue> issues
    ) {}
}
