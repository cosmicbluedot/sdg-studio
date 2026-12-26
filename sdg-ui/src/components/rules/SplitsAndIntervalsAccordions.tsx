import type {
  BusinessInvariantConfig,
  ForeignKeyDef,
  NonOverlappingRangeConfig,
  ScopedForeignKeyConfig,
  SiblingSplitConfig,
  TableConfig,
  TableDef,
} from '../../types';
import type { ParentColumnSource } from '../VisualConditionBuilder';
import { NonOverlappingIntervalsAccordion } from './NonOverlappingIntervalsAccordion';
import type { UndoDeleteNotifier } from './ruleAccordionShared';
import { ScopedFkAccordion } from './ScopedFkAccordion';
import { SiblingSplitsAccordion } from './SiblingSplitsAccordion';

export { NonOverlappingIntervalsAccordion, ScopedFkAccordion, SiblingSplitsAccordion };

interface SplitsAndIntervalsAccordionsProps {
  framelessSection?: 'splits' | 'scoped-fk' | 'intervals';
  tableKey: string;
  allTables: TableDef[];
  hasParentFks: boolean;
  externalParentFks: ForeignKeyDef[];
  drivingParentKey: string | null;
  drivingParentName?: string;
  columnOptions: string[];
  numericColumnOptions: string[];
  dateColumnOptions: string[];
  parentNumericColumnOptions: string[];
  parentColumnOptions?: string[];
  parentSources?: ParentColumnSource[];
  anchorDropdownData: { value: string; label: string }[];
  siblingSplits: SiblingSplitConfig[];
  scopedFks: ScopedForeignKeyConfig[];
  nonOverlappingRanges: NonOverlappingRangeConfig[];
  canEdit: boolean;
  autoVerify: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddInvariant?: (inv: BusinessInvariantConfig) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function SplitsAndIntervalsAccordions({
  framelessSection,
  tableKey,
  allTables,
  hasParentFks,
  externalParentFks,
  drivingParentKey,
  drivingParentName,
  columnOptions,
  numericColumnOptions,
  dateColumnOptions,
  parentNumericColumnOptions,
  parentColumnOptions,
  parentSources,
  anchorDropdownData,
  siblingSplits,
  scopedFks,
  nonOverlappingRanges,
  canEdit,
  autoVerify,
  onUpdateTableConfig,
  onAddInvariant,
  onShowUndoDelete,
}: SplitsAndIntervalsAccordionsProps) {
  const isFrameless = Boolean(framelessSection);
  const showSplits = framelessSection ? framelessSection === 'splits' : hasParentFks;
  const showScopedFk = framelessSection
    ? framelessSection === 'scoped-fk'
    : externalParentFks.length >= 2 || scopedFks.length > 0;
  const showIntervals = framelessSection
    ? framelessSection === 'intervals'
    : dateColumnOptions.length >= 2 || nonOverlappingRanges.length > 0;

  return (
    <>
      {showSplits && (
        <SiblingSplitsAccordion
          frameless={isFrameless}
          tableKey={tableKey}
          drivingParentKey={drivingParentKey}
          drivingParentName={drivingParentName}
          columnOptions={columnOptions}
          numericColumnOptions={numericColumnOptions}
          parentNumericColumnOptions={parentNumericColumnOptions}
          parentColumnOptions={parentColumnOptions}
          parentSources={parentSources}
          siblingSplits={siblingSplits}
          canEdit={canEdit}
          autoVerify={autoVerify}
          onUpdateTableConfig={onUpdateTableConfig}
          onAddInvariant={onAddInvariant}
          onShowUndoDelete={onShowUndoDelete}
        />
      )}
      {showScopedFk && (
        <ScopedFkAccordion
          frameless={isFrameless}
          tableKey={tableKey}
          allTables={allTables}
          externalParentFks={externalParentFks}
          columnOptions={columnOptions}
          scopedFks={scopedFks}
          canEdit={canEdit}
          autoVerify={autoVerify}
          onUpdateTableConfig={onUpdateTableConfig}
          onAddInvariant={onAddInvariant}
          onShowUndoDelete={onShowUndoDelete}
        />
      )}
      {showIntervals && (
        <NonOverlappingIntervalsAccordion
          frameless={isFrameless}
          tableKey={tableKey}
          drivingParentKey={drivingParentKey}
          columnOptions={columnOptions}
          dateColumnOptions={dateColumnOptions}
          anchorDropdownData={anchorDropdownData}
          nonOverlappingRanges={nonOverlappingRanges}
          canEdit={canEdit}
          autoVerify={autoVerify}
          onUpdateTableConfig={onUpdateTableConfig}
          onAddInvariant={onAddInvariant}
          onShowUndoDelete={onShowUndoDelete}
        />
      )}
    </>
  );
}
