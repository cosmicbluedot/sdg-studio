package dev.sdg.core.planner;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;

import java.util.List;

/**
 * Planned execution metadata for a single table within a {@link GenerationPlan}.
 */
public record TablePlan(
        TableDef table,
        TableMode mode,
        int targetRows,
        List<ForeignKeyDef> activeForeignKeys,
        List<ForeignKeyDef> selfReferencingForeignKeys,
        List<ForeignKeyDef> deferredForeignKeys
) {}
