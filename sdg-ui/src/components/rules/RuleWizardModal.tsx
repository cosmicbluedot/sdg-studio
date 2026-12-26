import { Button, Code, Divider, Group, Select, Stack, Switch, Text, TextInput } from '@mantine/core';
import { Plus } from 'lucide-react';
import { useMemo, useState } from 'react';
import {
  formatSqlTableName,
  formatTableId,
  type ProjectConfig,
  type ScopedFkFallbackPolicy,
  type TableDef,
} from '../../types';
import type { ParentColumnSource } from '../VisualConditionBuilder';
import { RuleWizardFieldSections } from './RuleWizardFieldSections';
import type { WizardRuleKind } from './ruleOverviewSummaries';
import { applyWizardRuleToConfig } from './ruleWizardBuilders';

export interface RuleWizardFormProps {
  wizardKind: WizardRuleKind;
  tables: TableDef[];
  tableByKey: Map<string, TableDef>;
  config: ProjectConfig;
  onConfigChange: (updated: ProjectConfig) => void;
  onClose: () => void;
}

function pickDefaultTableKey(
  kind: WizardRuleKind,
  tables: TableDef[],
  childTables: TableDef[],
  multiParentTables: TableDef[],
  multiDateTables: TableDef[]
): string | null {
  if (kind === 'cardinality' || kind === 'lifecycle' || kind === 'state-machine' || kind === 'split') {
    return childTables[0] ? formatTableId(childTables[0].id) : null;
  }
  if (kind === 'scoped-fk') {
    const pick = multiParentTables[0] ?? childTables[0];
    return pick ? formatTableId(pick.id) : null;
  }
  if (kind === 'intervals') {
    const pick = multiDateTables[0] ?? tables[0];
    return pick ? formatTableId(pick.id) : null;
  }
  return tables[0] ? formatTableId(tables[0].id) : null;
}

export function RuleWizardForm(p: RuleWizardFormProps) {
  const { wizardKind, tables, tableByKey, config, onConfigChange, onClose } = p;
  const childTables = useMemo(
    () => tables.filter((t) => t.foreignKeys.some((fk) => formatTableId(fk.targetTable) !== formatTableId(t.id))),
    [tables]
  );
  const multiParentTables = useMemo(
    () =>
      tables.filter(
        (t) => t.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== formatTableId(t.id)).length >= 2
      ),
    [tables]
  );
  const multiDateTables = useMemo(
    () => tables.filter((t) => t.columns.filter((c) => ['DATE', 'TIMESTAMP'].includes(c.logicalType)).length >= 2),
    [tables]
  );

  const [selectedTableKey, setSelectedTableKey] = useState<string | null>(() =>
    pickDefaultTableKey(wizardKind, tables, childTables, multiParentTables, multiDateTables)
  );
  const [autoVerify, setAutoVerify] = useState(true);

  const [ruleName, setRuleName] = useState('');
  const [condWhen, setCondWhen] = useState('');
  const [minCount, setMinCount] = useState<number | string>(1);
  const [maxCount, setMaxCount] = useState<number | string>(4);
  const [seqCol, setSeqCol] = useState<string | null>(null);
  const [dateCol, setDateCol] = useState<string | null>(null);
  const [anchorCol, setAnchorCol] = useState<string | null>(null);
  const [typeCol, setTypeCol] = useState<string | null>(null);
  const [step1Val, setStep1Val] = useState('CREATED');
  const [step2Val, setStep2Val] = useState('UPDATED');
  const [step3Val, setStep3Val] = useState('CLOSED');
  const [splitCol, setSplitCol] = useState<string | null>(null);
  const [splitTotal, setSplitTotal] = useState<number | string>(100);
  const [splitMode, setSplitMode] = useState<'PARTITION' | 'BALANCED_PAIRS'>('PARTITION');
  const [multiCols, setMultiCols] = useState<string[]>([]);
  const [xorRequired, setXorRequired] = useState(true);
  const [wizSfkFkCol, setWizSfkFkCol] = useState<string | null>(null);
  const [wizSfkMatchCol, setWizSfkMatchCol] = useState<string | null>(null);
  const [wizSfkLocalCol, setWizSfkLocalCol] = useState<string | null>(null);
  const [wizSfkFallback, setWizSfkFallback] = useState<ScopedFkFallbackPolicy>('NULL_IF_NULLABLE');
  const [wizSmInit, setWizSmInit] = useState('SUBMITTED');
  const [wizSmMid, setWizSmMid] = useState('IN_REVIEW');
  const [wizSmAccept, setWizSmAccept] = useState('APPROVED');
  const [wizSmReject, setWizSmReject] = useState('REJECTED');
  const [wizNrStartCol, setWizNrStartCol] = useState<string | null>(null);
  const [wizNrEndCol, setWizNrEndCol] = useState<string | null>(null);
  const [wizNrDurMin, setWizNrDurMin] = useState<number | string>(2);
  const [wizNrDurMax, setWizNrDurMax] = useState<number | string>(7);
  const [wizNrContiguous, setWizNrContiguous] = useState(false);
  const [wizNrMaxConc, setWizNrMaxConc] = useState<number | string>(1);

  const wizardTableOptions = useMemo(() => {
    const list =
      wizardKind === 'cardinality' ||
      wizardKind === 'lifecycle' ||
      wizardKind === 'state-machine' ||
      wizardKind === 'split'
        ? childTables
        : wizardKind === 'scoped-fk'
          ? multiParentTables.length > 0
            ? multiParentTables
            : childTables
          : wizardKind === 'intervals'
            ? multiDateTables.length > 0
              ? multiDateTables
              : tables
            : tables;
    return list.map((t) => ({ value: formatTableId(t.id), label: formatSqlTableName(t.id) }));
  }, [wizardKind, childTables, multiParentTables, multiDateTables, tables]);

  const activeTableDef = selectedTableKey ? (tableByKey.get(selectedTableKey) ?? null) : null;
  const externalParentFks = useMemo(
    () =>
      activeTableDef
        ? activeTableDef.foreignKeys.filter((f) => formatTableId(f.targetTable) !== formatTableId(activeTableDef.id))
        : [],
    [activeTableDef]
  );
  const drivingParentDef = useMemo(() => {
    const fk = externalParentFks[0];
    if (!fk) return null;
    return tableByKey.get(formatTableId(fk.targetTable)) ?? null;
  }, [externalParentFks, tableByKey]);

  const wizardParentSources = useMemo<ParentColumnSource[]>(() => {
    const out: ParentColumnSource[] = [];
    const seen = new Set<string>();
    for (let i = 0; i < externalParentFks.length; i++) {
      const fk = externalParentFks[i];
      const targetFq = formatTableId(fk.targetTable);
      const fkCol = fk.sourceColumns[0] ?? fk.targetTable.name;
      if (seen.has(`${fkCol}::${targetFq}`)) continue;
      seen.add(`${fkCol}::${targetFq}`);
      const pDef = tableByKey.get(targetFq);
      if (!pDef) continue;
      out.push({
        fkColumn: fkCol,
        parentName: pDef.id.name,
        isDriving: i === 0,
        columns: pDef.columns.map((c) => c.name),
      });
    }
    return out;
  }, [externalParentFks, tableByKey]);

  const parentColOptions = drivingParentDef?.columns.map((c) => c.name) ?? [];
  const tableColOptions = activeTableDef?.columns.map((c) => c.name) ?? [];
  const nullableColOptions = activeTableDef?.columns.filter((c) => c.nullable).map((c) => c.name) ?? [];
  const numericColOptions =
    activeTableDef?.columns
      .filter((c) => ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE'].includes(c.logicalType))
      .map((c) => c.name) ?? [];
  const dateColOptions =
    activeTableDef?.columns.filter((c) => ['DATE', 'TIMESTAMP'].includes(c.logicalType)).map((c) => c.name) ?? [];
  const parentDateColOptions =
    drivingParentDef?.columns.filter((c) => ['DATE', 'TIMESTAMP'].includes(c.logicalType)).map((c) => c.name) ?? [];
  const wizScopedTargetCols = useMemo(() => {
    if (!wizSfkFkCol) return [];
    const fk = externalParentFks.find((f) => f.sourceColumns[0] === wizSfkFkCol);
    if (!fk) return [];
    return tableByKey.get(formatTableId(fk.targetTable))?.columns.map((c) => c.name) ?? [];
  }, [wizSfkFkCol, externalParentFks, tableByKey]);

  function handleWizardSave() {
    if (!selectedTableKey || !activeTableDef) return;
    const updated = applyWizardRuleToConfig(config, {
      wizardKind,
      selectedTableKey,
      activeTableDef,
      drivingParentDef,
      externalParentFks,
      autoVerify,
      ruleName,
      condWhen,
      minCount,
      maxCount,
      seqCol,
      dateCol,
      anchorCol,
      typeCol,
      step1Val,
      step2Val,
      step3Val,
      splitCol,
      splitTotal,
      splitMode,
      multiCols,
      xorRequired,
      wizSfkFkCol,
      wizSfkMatchCol,
      wizSfkLocalCol,
      wizSfkFallback,
      wizSmInit,
      wizSmMid,
      wizSmAccept,
      wizSmReject,
      wizNrStartCol,
      wizNrEndCol,
      wizNrDurMin,
      wizNrDurMax,
      wizNrContiguous,
      wizNrMaxConc,
    });
    if (updated) onConfigChange(updated);
    onClose();
  }

  return (
    <Stack gap="sm">
      <Select
        size="xs"
        label={
          wizardKind === 'cardinality' ||
          wizardKind === 'lifecycle' ||
          wizardKind === 'state-machine' ||
          wizardKind === 'split'
            ? '1. Which child table should this rule apply to?'
            : '1. Which table should this rule apply to?'
        }
        data={wizardTableOptions}
        value={selectedTableKey}
        onChange={(v) => {
          setSelectedTableKey(v);
          setCondWhen('');
          setMultiCols([]);
          setSplitCol(null);
          setSeqCol(null);
          setDateCol(null);
          setTypeCol(null);
        }}
      />

      {drivingParentDef &&
        (wizardKind === 'cardinality' ||
          wizardKind === 'lifecycle' ||
          wizardKind === 'state-machine' ||
          wizardKind === 'split') && (
          <Text size="xs" c="dimmed">
            Linked parent table: <Code>{formatSqlTableName(drivingParentDef.id)}</Code>
          </Text>
        )}

      <TextInput
        size="xs"
        label="Rule Name (optional)"
        placeholder="e.g. Enterprise plan gets 3-6 seats"
        value={ruleName}
        onChange={(e) => setRuleName(e.currentTarget.value)}
      />

      <RuleWizardFieldSections
        wizardKind={wizardKind}
        parentColOptions={parentColOptions}
        wizardParentSources={wizardParentSources}
        tableColOptions={tableColOptions}
        nullableColOptions={nullableColOptions}
        numericColOptions={numericColOptions}
        dateColOptions={dateColOptions}
        parentDateColOptions={parentDateColOptions}
        externalParentFks={externalParentFks}
        wizScopedTargetCols={wizScopedTargetCols}
        condWhen={condWhen}
        setCondWhen={setCondWhen}
        minCount={minCount}
        setMinCount={setMinCount}
        maxCount={maxCount}
        setMaxCount={setMaxCount}
        seqCol={seqCol}
        setSeqCol={setSeqCol}
        dateCol={dateCol}
        setDateCol={setDateCol}
        anchorCol={anchorCol}
        setAnchorCol={setAnchorCol}
        typeCol={typeCol}
        setTypeCol={setTypeCol}
        step1Val={step1Val}
        setStep1Val={setStep1Val}
        step2Val={step2Val}
        setStep2Val={setStep2Val}
        step3Val={step3Val}
        setStep3Val={setStep3Val}
        splitCol={splitCol}
        setSplitCol={setSplitCol}
        splitTotal={splitTotal}
        setSplitTotal={setSplitTotal}
        splitMode={splitMode}
        setSplitMode={setSplitMode}
        multiCols={multiCols}
        setMultiCols={setMultiCols}
        xorRequired={xorRequired}
        setXorRequired={setXorRequired}
        wizSfkFkCol={wizSfkFkCol}
        setWizSfkFkCol={setWizSfkFkCol}
        wizSfkMatchCol={wizSfkMatchCol}
        setWizSfkMatchCol={setWizSfkMatchCol}
        wizSfkLocalCol={wizSfkLocalCol}
        setWizSfkLocalCol={setWizSfkLocalCol}
        wizSfkFallback={wizSfkFallback}
        setWizSfkFallback={setWizSfkFallback}
        wizSmInit={wizSmInit}
        setWizSmInit={setWizSmInit}
        wizSmMid={wizSmMid}
        setWizSmMid={setWizSmMid}
        wizSmAccept={wizSmAccept}
        setWizSmAccept={setWizSmAccept}
        wizSmReject={wizSmReject}
        setWizSmReject={setWizSmReject}
        wizNrStartCol={wizNrStartCol}
        setWizNrStartCol={setWizNrStartCol}
        wizNrEndCol={wizNrEndCol}
        setWizNrEndCol={setWizNrEndCol}
        wizNrDurMin={wizNrDurMin}
        setWizNrDurMin={setWizNrDurMin}
        wizNrDurMax={wizNrDurMax}
        setWizNrDurMax={setWizNrDurMax}
        wizNrContiguous={wizNrContiguous}
        setWizNrContiguous={setWizNrContiguous}
        wizNrMaxConc={wizNrMaxConc}
        setWizNrMaxConc={setWizNrMaxConc}
      />

      <Divider />
      <Switch
        size="xs"
        checked={autoVerify}
        onChange={(e) => setAutoVerify(e.currentTarget.checked)}
        label="Automatically verify 0 violations in Quality Report (no need to add a second check!)"
      />
      <Group justify="flex-end">
        <Button size="xs" variant="default" onClick={onClose}>
          Cancel
        </Button>
        <Button size="xs" leftSection={<Plus size={13} />} onClick={handleWizardSave} disabled={!selectedTableKey}>
          Create Business Rule
        </Button>
      </Group>
    </Stack>
  );
}
