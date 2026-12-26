import { Badge, Group, Stack, Text } from '@mantine/core';
import { CategoricalDependenciesEditor, NullGroupsEditor, TimeSeriesDriftsEditor } from '../AdvancedStatsRulesEditors';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { LinkedColumnsEditor } from '../LinkedColumnsEditor';
import { RULE_GUIDE_META, RuleExamplePopover } from '../RuleExamplePopover';
import { CardinalityRuleAccordion } from './CardinalityRuleAccordion';
import { DagEdgesEditor } from './DagEdgesEditor';
import { LifecycleRuleAccordion } from './LifecycleRuleAccordion';
import { PolymorphicFkEditor } from './PolymorphicFkEditor';
import { RowConstraintsAccordions } from './RowConstraintsAccordions';
import { SelfRefHierarchyAccordion } from './SelfRefHierarchyAccordion';
import { SplitsAndIntervalsAccordions } from './SplitsAndIntervalsAccordions';
import { StateAccumulatorsEditor } from './StateAccumulatorsEditor';
import { StateMachineRuleAccordion } from './StateMachineRuleAccordion';
import type { TableRuleEditorSharedProps } from './TableRuleEditorDrawer';
import type { TableRuleSectionMeta } from './tableRuleLedgerHelpers';

interface TableRuleSectionContentProps {
  props: TableRuleEditorSharedProps;
  activeSection: BusinessRuleSectionId;
  activeMeta: TableRuleSectionMeta | null;
}

function SectionHeading({ activeMeta }: { activeMeta: TableRuleSectionMeta | null }) {
  if (!activeMeta) return null;
  return (
    <div>
      <Group gap="xs">
        <Text size="sm" fw={700}>
          {RULE_GUIDE_META[activeMeta.guideId].title}
        </Text>
        <Badge size="xs" variant="light" color="gray">
          {activeMeta.group}
        </Badge>
        <RuleExamplePopover ruleId={activeMeta.guideId} size="sm" />
      </Group>
      <Text size="xs" c="dimmed" mt={2}>
        {activeMeta.summary}
      </Text>
    </div>
  );
}

export function TableRuleSectionContent({ props, activeSection, activeMeta }: TableRuleSectionContentProps) {
  const {
    projectConfig,
    table,
    tableKey,
    allTables,
    tableConfig,
    canEdit,
    hasParentFks,
    externalParentFks,
    parentTableOptions,
    drivingParentKey,
    drivingParentName,
    columnOptions,
    nullableColumnOptions,
    dateColumnOptions,
    numericColumnOptions,
    parentColumnOptions,
    parentNumericColumnOptions,
    parentSources,
    anchorDropdownData,
    autoVerify,
    onUpdateTableConfig,
    onAddInvariant,
    onShowUndoDelete,
  } = props;

  if (
    activeSection === 'linked-columns' ||
    activeSection === 'null-groups' ||
    activeSection === 'time-series' ||
    activeSection === 'cat-deps' ||
    activeSection === 'state-accumulators' ||
    activeSection === 'dag-edges' ||
    activeSection === 'polymorphic-fk'
  ) {
    return (
      <Stack gap="sm">
        <SectionHeading activeMeta={activeMeta} />
        {activeSection === 'linked-columns' && (
          <LinkedColumnsEditor
            table={table}
            allTables={allTables}
            projectConfig={projectConfig}
            tableConfig={tableConfig}
            canEdit={canEdit}
            onUpdate={(next) => onUpdateTableConfig({ linkedColumns: next })}
          />
        )}
        {activeSection === 'null-groups' && (
          <NullGroupsEditor
            table={table}
            tableConfig={tableConfig}
            canEdit={canEdit}
            onUpdate={(next) => onUpdateTableConfig({ nullGroups: next })}
          />
        )}
        {activeSection === 'time-series' && (
          <TimeSeriesDriftsEditor
            table={table}
            allTables={allTables}
            tableConfig={tableConfig}
            canEdit={canEdit}
            onUpdate={(next) => onUpdateTableConfig({ timeSeriesDrifts: next })}
          />
        )}
        {activeSection === 'cat-deps' && (
          <CategoricalDependenciesEditor
            table={table}
            allTables={allTables}
            tableConfig={tableConfig}
            canEdit={canEdit}
            onUpdate={(next) => onUpdateTableConfig({ categoricalDependencies: next })}
          />
        )}
        {activeSection === 'state-accumulators' && (
          <StateAccumulatorsEditor
            tableConfig={tableConfig}
            columnOptions={columnOptions}
            numericColumnOptions={numericColumnOptions}
            parentTableOptions={parentTableOptions}
            drivingParentKey={drivingParentKey}
            canEdit={canEdit}
            onUpdateTableConfig={onUpdateTableConfig}
            onShowUndoDelete={onShowUndoDelete}
          />
        )}
        {activeSection === 'dag-edges' && (
          <DagEdgesEditor
            tableConfig={tableConfig}
            columnOptions={columnOptions}
            canEdit={canEdit}
            onUpdateTableConfig={onUpdateTableConfig}
            onShowUndoDelete={onShowUndoDelete}
          />
        )}
        {activeSection === 'polymorphic-fk' && (
          <PolymorphicFkEditor
            allTables={allTables}
            tableConfig={tableConfig}
            columnOptions={columnOptions}
            canEdit={canEdit}
            onUpdateTableConfig={onUpdateTableConfig}
            onShowUndoDelete={onShowUndoDelete}
          />
        )}
      </Stack>
    );
  }

  return (
    <Stack gap="sm">
      {activeSection === 'cardinality' && hasParentFks && (
        <CardinalityRuleAccordion
          frameless
          tableName={table.id.name}
          tableKey={tableKey}
          pcrRules={tableConfig.parentCardinalityRules ?? []}
          existingParentTable={tableConfig.parentTable}
          drivingParentKey={drivingParentKey}
          columnOptions={columnOptions}
          parentColumnOptions={parentColumnOptions}
          parentSources={parentSources}
          canEdit={canEdit}
          autoVerify={autoVerify}
          onUpdateTableConfig={onUpdateTableConfig}
          onAddInvariant={onAddInvariant}
          onShowUndoDelete={onShowUndoDelete}
        />
      )}
      {activeSection === 'lifecycle' && hasParentFks && (
        <LifecycleRuleAccordion
          frameless
          lifecycle={tableConfig.lifecycleChain}
          canEdit={canEdit}
          parentTableOptions={parentTableOptions}
          drivingParentKey={drivingParentKey}
          columnOptions={columnOptions}
          dateColumnOptions={dateColumnOptions}
          parentColumnOptions={parentColumnOptions}
          parentSources={parentSources}
          anchorDropdownData={anchorDropdownData}
          onUpdateTableConfig={onUpdateTableConfig}
          onShowUndoDelete={onShowUndoDelete}
        />
      )}
      {activeSection === 'state-machine' && hasParentFks && (
        <StateMachineRuleAccordion
          frameless
          tableName={table.id.name}
          tableKey={tableKey}
          stateMachine={tableConfig.stateMachine}
          canEdit={canEdit}
          autoVerify={autoVerify}
          parentTableOptions={parentTableOptions}
          drivingParentKey={drivingParentKey}
          columnOptions={columnOptions}
          dateColumnOptions={dateColumnOptions}
          parentColumnOptions={parentColumnOptions}
          parentSources={parentSources}
          anchorDropdownData={anchorDropdownData}
          onUpdateTableConfig={onUpdateTableConfig}
          onAddInvariant={onAddInvariant}
          onShowUndoDelete={onShowUndoDelete}
        />
      )}
      {(activeSection === 'splits' || activeSection === 'scoped-fk' || activeSection === 'intervals') && (
        <SplitsAndIntervalsAccordions
          framelessSection={activeSection}
          tableKey={tableKey}
          allTables={allTables}
          hasParentFks={hasParentFks}
          externalParentFks={externalParentFks}
          drivingParentKey={drivingParentKey}
          drivingParentName={drivingParentName}
          columnOptions={columnOptions}
          numericColumnOptions={numericColumnOptions}
          dateColumnOptions={dateColumnOptions}
          parentNumericColumnOptions={parentNumericColumnOptions}
          parentColumnOptions={parentColumnOptions}
          parentSources={parentSources}
          anchorDropdownData={anchorDropdownData}
          siblingSplits={tableConfig.siblingSplits ?? []}
          scopedFks={tableConfig.scopedForeignKeys ?? []}
          nonOverlappingRanges={tableConfig.nonOverlappingRanges ?? []}
          canEdit={canEdit}
          autoVerify={autoVerify}
          onUpdateTableConfig={onUpdateTableConfig}
          onAddInvariant={onAddInvariant}
          onShowUndoDelete={onShowUndoDelete}
        />
      )}
      {(activeSection === 'xor' || activeSection === 'unique' || activeSection === 'row-rules') && (
        <RowConstraintsAccordions
          framelessSection={activeSection}
          tableKey={tableKey}
          columnOptions={columnOptions}
          nullableColumnOptions={nullableColumnOptions}
          exclusiveGroups={tableConfig.exclusiveGroups ?? []}
          logicalUniques={tableConfig.logicalUniqueKeys ?? []}
          rowInvariants={tableConfig.rowInvariants ?? []}
          canEdit={canEdit}
          autoVerify={autoVerify}
          onUpdateTableConfig={onUpdateTableConfig}
          onAddInvariant={onAddInvariant}
          onShowUndoDelete={onShowUndoDelete}
        />
      )}
      {activeSection === 'hierarchy' && (
        <SelfRefHierarchyAccordion
          frameless
          selfRef={tableConfig.selfRefHierarchy}
          canEdit={canEdit}
          onUpdateTableConfig={onUpdateTableConfig}
          onShowUndoDelete={onShowUndoDelete}
        />
      )}
    </Stack>
  );
}
