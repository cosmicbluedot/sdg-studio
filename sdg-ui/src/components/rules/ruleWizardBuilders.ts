import {
  type BusinessInvariantConfig,
  type ForeignKeyDef,
  formatTableId,
  type ProjectConfig,
  type ScopedFkFallbackPolicy,
  type TableConfig,
  type TableDef,
} from '../../types';
import type { WizardRuleKind } from './ruleOverviewSummaries';

export interface WizardFormValues {
  wizardKind: WizardRuleKind;
  selectedTableKey: string;
  activeTableDef: TableDef;
  drivingParentDef: TableDef | null;
  externalParentFks: ForeignKeyDef[];
  autoVerify: boolean;
  ruleName: string;
  condWhen: string;
  minCount: number | string;
  maxCount: number | string;
  seqCol: string | null;
  dateCol: string | null;
  anchorCol: string | null;
  typeCol: string | null;
  step1Val: string;
  step2Val: string;
  step3Val: string;
  splitCol: string | null;
  splitTotal: number | string;
  splitMode: 'PARTITION' | 'BALANCED_PAIRS';
  multiCols: string[];
  xorRequired: boolean;
  wizSfkFkCol: string | null;
  wizSfkMatchCol: string | null;
  wizSfkLocalCol: string | null;
  wizSfkFallback: ScopedFkFallbackPolicy;
  wizSmInit: string;
  wizSmMid: string;
  wizSmAccept: string;
  wizSmReject: string;
  wizNrStartCol: string | null;
  wizNrEndCol: string | null;
  wizNrDurMin: number | string;
  wizNrDurMax: number | string;
  wizNrContiguous: boolean;
  wizNrMaxConc: number | string;
}

export function applyWizardRuleToConfig(config: ProjectConfig, v: WizardFormValues): ProjectConfig | null {
  const { selectedTableKey, activeTableDef, drivingParentDef, externalParentFks, autoVerify, wizardKind } = v;
  const parentKey = drivingParentDef ? formatTableId(drivingParentDef.id) : undefined;

  const patchTable = (
    updater: (prev: TableConfig) => TableConfig,
    newInvariant?: BusinessInvariantConfig
  ): ProjectConfig => {
    const prevTables = config.tables ?? {};
    const existing = prevTables[selectedTableKey] ?? { mode: 'GENERATE', columns: {} };
    const updatedTables = { ...prevTables, [selectedTableKey]: updater(existing) };
    const nextInvariants = newInvariant ? [...(config.invariants ?? []), newInvariant] : config.invariants;
    return { ...config, tables: updatedTables, invariants: nextInvariants };
  };

  if (wizardKind === 'cardinality') {
    const min = Number(v.minCount) || 0;
    const max = Math.max(min, Number(v.maxCount) || 0);
    const name = v.ruleName.trim() || `${activeTableDef.id.name}: ${min}–${max} rows`;
    const inv: BusinessInvariantConfig | undefined =
      autoVerify && parentKey
        ? {
            name: `Verify: ${name}`,
            type: 'PARENT_CHILD_CARDINALITY',
            table: parentKey,
            childTable: selectedTableKey,
            when: v.condWhen ? v.condWhen.replace(/#parent\[/g, '#row[') : undefined,
            minCount: min,
            maxCount: max,
          }
        : undefined;
    return patchTable(
      (prev) => ({
        ...prev,
        parentTable: prev.parentTable || parentKey,
        parentCardinalityRules: [
          ...(prev.parentCardinalityRules ?? []),
          { name, when: v.condWhen.trim() || undefined, minPerParent: min, maxPerParent: max },
        ],
      }),
      inv
    );
  }

  if (wizardKind === 'lifecycle') {
    const steps = [
      {
        name: v.step1Val || 'Start',
        minCount: 1,
        maxCount: 1,
        dayGapMin: 0,
        dayGapMax: 0,
        columnOverrides:
          v.typeCol && v.step1Val
            ? { [v.typeCol]: { type: 'CONSTANT' as const, constantValue: v.step1Val } }
            : undefined,
      },
      ...(v.step2Val.trim()
        ? [
            {
              name: v.step2Val,
              minCount: 0,
              maxCount: 3,
              dayGapMin: 15,
              dayGapMax: 90,
              columnOverrides: v.typeCol
                ? { [v.typeCol]: { type: 'CONSTANT' as const, constantValue: v.step2Val } }
                : undefined,
            },
          ]
        : []),
      ...(v.step3Val.trim()
        ? [
            {
              name: v.step3Val,
              minCount: 0,
              maxCount: 1,
              probability: 0.35,
              dayGapMin: 15,
              dayGapMax: 120,
              columnOverrides: v.typeCol
                ? { [v.typeCol]: { type: 'CONSTANT' as const, constantValue: v.step3Val } }
                : undefined,
            },
          ]
        : []),
    ];
    const inv: BusinessInvariantConfig | undefined = autoVerify
      ? {
          name: `Verify lifecycle on ${activeTableDef.id.name}`,
          type: 'LIFECYCLE_ORDER',
          table: selectedTableKey,
          orderByColumn: v.seqCol || undefined,
          monotonicDateColumn: v.dateCol || undefined,
          firstMatchExpression: v.typeCol && v.step1Val ? `#row['${v.typeCol}'] == '${v.step1Val}'` : undefined,
        }
      : undefined;
    return patchTable(
      (prev) => ({
        ...prev,
        parentTable: prev.parentTable || parentKey,
        lifecycleChain: {
          parentTable: parentKey,
          sequenceColumn: v.seqCol || undefined,
          dateColumn: v.dateCol || undefined,
          anchorDateExpression: v.anchorCol ? `#parent['${v.anchorCol}']` : undefined,
          businessDaysOnly: true,
          steps,
        },
      }),
      inv
    );
  }

  if (wizardKind === 'split' && v.splitCol) {
    const splitCol = v.splitCol;
    const tot = Number(v.splitTotal) || 100;
    const name = v.ruleName.trim() || `${splitCol} sums to ${tot}`;
    const inv: BusinessInvariantConfig | undefined =
      autoVerify && v.splitMode === 'PARTITION'
        ? {
            name: `Verify: ${name}`,
            type: 'SIBLING_SUM',
            table: selectedTableKey,
            sumColumn: splitCol,
            expectedTotal: tot,
            tolerance: 0,
          }
        : undefined;
    return patchTable(
      (prev) => ({
        ...prev,
        parentTable: prev.parentTable || parentKey,
        minPerParent: prev.minPerParent ?? 1,
        maxPerParent: prev.maxPerParent ?? 4,
        siblingSplits: [
          ...(prev.siblingSplits ?? []),
          {
            name,
            column: splitCol,
            mode: v.splitMode,
            targetTotal: v.splitMode === 'PARTITION' ? tot : undefined,
            scale: 2,
          },
        ],
      }),
      inv
    );
  }

  if (wizardKind === 'xor' && v.multiCols.length >= 2) {
    const name = v.ruleName.trim() || `XOR (${v.multiCols.join(' / ')})`;
    const inv: BusinessInvariantConfig | undefined = autoVerify
      ? {
          name: `Verify: ${name}`,
          type: 'EXCLUSIVE_GROUP',
          table: selectedTableKey,
          columns: v.multiCols,
          required: v.xorRequired,
        }
      : undefined;
    return patchTable(
      (prev) => ({
        ...prev,
        exclusiveGroups: [...(prev.exclusiveGroups ?? []), { name, columns: v.multiCols, required: v.xorRequired }],
      }),
      inv
    );
  }

  if (wizardKind === 'unique' && v.multiCols.length >= 1) {
    const name = v.ruleName.trim() || `Unique (${v.multiCols.join(', ')})`;
    const inv: BusinessInvariantConfig | undefined = autoVerify
      ? {
          name: `Verify: ${name}`,
          type: 'LOGICAL_UNIQUE',
          table: selectedTableKey,
          columns: v.multiCols,
          when: v.condWhen.trim() || undefined,
        }
      : undefined;
    return patchTable(
      (prev) => ({
        ...prev,
        logicalUniqueKeys: [
          ...(prev.logicalUniqueKeys ?? []),
          { name, columns: v.multiCols, where: v.condWhen.trim() || undefined },
        ],
      }),
      inv
    );
  }

  if (wizardKind === 'state-machine' && v.typeCol) {
    const typeCol = v.typeCol;
    const sInit = v.wizSmInit.trim() || 'SUBMITTED';
    const sMid = v.wizSmMid.trim() || 'IN_REVIEW';
    const sAcc = v.wizSmAccept.trim() || 'APPROVED';
    const sRej = v.wizSmReject.trim() || 'REJECTED';
    const inv: BusinessInvariantConfig | undefined = autoVerify
      ? {
          name: `Verify state machine on ${activeTableDef.id.name}`,
          type: 'STATE_MACHINE',
          table: selectedTableKey,
          stateColumn: typeCol,
          orderByColumn: v.seqCol || undefined,
          monotonicDateColumn: v.dateCol || undefined,
          initialState: sInit,
        }
      : undefined;
    return patchTable(
      (prev) => ({
        ...prev,
        parentTable: prev.parentTable || parentKey,
        stateMachine: {
          name: v.ruleName.trim() || `${activeTableDef.id.name} State Machine`,
          parentTable: parentKey,
          stateColumn: typeCol,
          sequenceColumn: v.seqCol || undefined,
          dateColumn: v.dateCol || undefined,
          anchorDateExpression: v.anchorCol ? `#parent['${v.anchorCol}']` : undefined,
          businessDaysOnly: true,
          initialState: sInit,
          maxTransitions: 12,
          maxVisitsPerState: 2,
          states: [
            { name: sInit, dayGapMin: 0, dayGapMax: 0, transitions: [{ to: sMid, weight: 100 }] },
            {
              name: sMid,
              dayGapMin: 1,
              dayGapMax: 5,
              transitions: [
                { to: sAcc, weight: 70 },
                { to: sRej, weight: 30 },
              ],
            },
            { name: sAcc, terminal: true, dayGapMin: 1, dayGapMax: 3, transitions: [] },
            { name: sRej, terminal: true, dayGapMin: 1, dayGapMax: 3, transitions: [] },
          ],
        },
      }),
      inv
    );
  }

  if (wizardKind === 'scoped-fk' && v.wizSfkFkCol && v.wizSfkMatchCol && v.wizSfkLocalCol) {
    const matchedFk = externalParentFks.find((fk) => fk.sourceColumns[0] === v.wizSfkFkCol);
    const fkCols = matchedFk ? matchedFk.sourceColumns : [v.wizSfkFkCol];
    const name = v.ruleName.trim() || `${v.wizSfkFkCol} matches ${v.wizSfkLocalCol}`;
    const matchColumn = v.wizSfkMatchCol;
    const localColumn = v.wizSfkLocalCol;
    const inv: BusinessInvariantConfig | undefined = autoVerify
      ? {
          name: `Verify: ${name}`,
          type: 'SCOPED_FK',
          table: selectedTableKey,
          fkColumns: fkCols,
          matchColumn,
          localColumn,
        }
      : undefined;
    return patchTable(
      (prev) => ({
        ...prev,
        scopedForeignKeys: [
          ...(prev.scopedForeignKeys ?? []),
          {
            name,
            fkColumns: fkCols,
            matchColumn,
            localColumn,
            fallbackPolicy: v.wizSfkFallback,
          },
        ],
      }),
      inv
    );
  }

  if (wizardKind === 'intervals' && v.wizNrStartCol && v.wizNrEndCol && v.wizNrStartCol !== v.wizNrEndCol) {
    const startColumn = v.wizNrStartCol;
    const endColumn = v.wizNrEndCol;
    const dMin = Math.max(0, Number(v.wizNrDurMin) || 0);
    const dMax = Math.max(dMin, Number(v.wizNrDurMax) || dMin);
    const maxConc = Math.max(1, Number(v.wizNrMaxConc) || 1);
    const name = v.ruleName.trim() || `No overlap on ${startColumn}..${endColumn}`;
    const inv: BusinessInvariantConfig | undefined = autoVerify
      ? {
          name: `Verify: ${name}`,
          type: 'NON_OVERLAPPING_RANGE',
          table: selectedTableKey,
          columns: v.multiCols.length > 0 ? v.multiCols : undefined,
          startColumn,
          endColumn,
          maxConcurrent: maxConc,
        }
      : undefined;
    return patchTable(
      (prev) => ({
        ...prev,
        nonOverlappingRanges: [
          ...(prev.nonOverlappingRanges ?? []),
          {
            name,
            parentTable: parentKey,
            partitionColumns: v.multiCols.length > 0 ? v.multiCols : undefined,
            startColumn,
            endColumn,
            anchorDateExpression: v.anchorCol ? `#parent['${v.anchorCol}']` : undefined,
            minDurationDays: dMin,
            maxDurationDays: dMax,
            minGapDays: v.wizNrContiguous ? 0 : 1,
            maxGapDays: v.wizNrContiguous ? 0 : 14,
            contiguous: v.wizNrContiguous || undefined,
            maxConcurrent: maxConc,
          },
        ],
      }),
      inv
    );
  }

  return null;
}
