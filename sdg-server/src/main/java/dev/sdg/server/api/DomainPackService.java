package dev.sdg.server.api;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.packs.DomainPack;
import dev.sdg.core.packs.DomainPackApplier;
import dev.sdg.core.packs.DomainPackId;
import dev.sdg.core.packs.DomainPackRegistry;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.api.DomainPackDtos.*;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Service backing built-in {@link DomainPack} discovery and RBAC-guarded project pack application.
 */
@Service
public class DomainPackService {

    private final WorkspaceService workspaceService;
    private final AuthorizationService authz;

    public DomainPackService(WorkspaceService workspaceService, AuthorizationService authz) {
        this.workspaceService = workspaceService;
        this.authz = authz;
    }

    public PackCatalogResponse listPacks() {
        authz.currentPrincipal();
        List<DomainPack> all = DomainPackRegistry.listAll();
        List<PackSummary> summaries = new ArrayList<>(all.size());
        for (DomainPack pack : all) {
            String slug = DomainPackId.fromString(pack.getId())
                    .map(DomainPackId::slug)
                    .orElse(pack.getId() != null ? pack.getId().toLowerCase(Locale.ROOT).replace('_', '-') : "");
            List<String> presets = pack.getHolidayCalendar() != null
                    ? pack.getHolidayCalendar().getPresets().stream().map(Enum::name).toList()
                    : List.of();
            summaries.add(new PackSummary(
                    pack.getId(),
                    slug,
                    pack.getName(),
                    pack.getDomain(),
                    pack.getDescription(),
                    List.copyOf(pack.getHighlights()),
                    List.copyOf(pack.getTables().keySet()),
                    presets,
                    countPackRules(pack)
            ));
        }
        return new PackCatalogResponse(List.copyOf(summaries));
    }

    public ApplyPackResponse applyPack(String project, ApplyPackRequest req) throws IOException {
        String safe = WorkspaceService.sanitizeWorkspaceName(project);
        authz.requirePermission(safe, Permission.PROJECT_EDIT);

        DomainPack pack = DomainPackRegistry.getRequired(req.packId());
        ProjectConfig base = req.draftConfig() != null ? req.draftConfig() : workspaceService.getConfig(safe);
        SchemaModel schema = workspaceService.resolveSchema(safe, base);
        SchemaModel filterSchema = (schema != null && !schema.tables().isEmpty()) ? schema : null;

        boolean overwrite = Boolean.TRUE.equals(req.overwriteExisting());
        DomainPackApplier.ApplyResult applied = DomainPackApplier.apply(filterSchema, base, pack, overwrite);

        boolean shouldSave = req.save() == null || Boolean.TRUE.equals(req.save());
        ProjectConfig finalCfg = applied.config();
        Integer version = null;
        if (shouldSave) {
            finalCfg = workspaceService.saveConfig(
                    safe, finalCfg, req.expectedVersion(), "Applied domain pack " + pack.getId());
            version = workspaceService.getVersion(safe);
        }

        List<ValidationIssue> issues = filterSchema != null
                ? workspaceService.validateDetailed(filterSchema, finalCfg)
                : List.of();

        return new ApplyPackResponse(
                pack.getId(),
                pack.getName(),
                applied.tablesUpdated(),
                applied.rulesAdded(),
                applied.rulesOverwritten(),
                applied.appliedSummaries(),
                shouldSave,
                version,
                finalCfg,
                issues
        );
    }

    private static int countPackRules(DomainPack pack) {
        int count = pack.getTemplates().size()
                + pack.getLogicalForeignKeys().size()
                + pack.getInvariants().size()
                + pack.getAssertions().size();
        for (TableConfig tc : pack.getTables().values()) {
            if (tc == null) continue;
            count += tc.getColumns().size()
                    + tc.getStateAccumulators().size()
                    + tc.getSiblingSplits().size()
                    + tc.getNonOverlappingRanges().size()
                    + tc.getLinkedColumns().size()
                    + tc.getNullGroups().size()
                    + tc.getCorrelatedGroups().size()
                    + tc.getDagEdges().size()
                    + tc.getPolymorphicForeignKeys().size()
                    + tc.getScopedForeignKeys().size()
                    + tc.getTimeSeriesDrifts().size()
                    + (tc.getLifecycleChain() != null ? 1 : 0)
                    + (tc.getStateMachine() != null ? 1 : 0);
        }
        return count;
    }
}
