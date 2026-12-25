import { useMemo, useState } from 'react';
import {
  Button,
  Code,
  Divider,
  Group,
  Modal,
  MultiSelect,
  NumberInput,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import { Plus } from 'lucide-react';
import {
  formatSqlTableName,
  formatTableId,
  type ProjectConfig,
  type ScopedFkFallbackPolicy,
  type TableDef,
} from '../../types';
import { RULE_GUIDE_META, RuleExamplePopover, type RuleGuideId } from '../RuleExamplePopover';
import { VisualConditionBuilder, type ParentColumnSource } from '../VisualConditionBuilder';
import type { WizardRuleKind } from './ruleOverviewSummaries';
import { applyWizardRuleToConfig } from './ruleWizardBuilders';

interface RuleWizardModalProps {
  opened: boolean;
  wizardKind: WizardRuleKind;
  sessionKey: number;
  tables: TableDef[];
  tableByKey: Map<string, TableDef>;
  config: ProjectConfig;
  onConfigChange: (updated: ProjectConfig) => void;
  onClose: () => void;
}

interface RuleWizardFormProps {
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

  // Wizard inputs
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
  // Tier-1 wizard inputs (Same-Owner FK, State Machine, Non-Overlapping Intervals)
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

      {wizardKind === 'cardinality' && (
        <>
          <VisualConditionBuilder
            variable="parent"
            columns={parentColOptions}
            parentSources={wizardParentSources}
            value={condWhen}
            onChange={setCondWhen}
            label="2. When parent row matches"
          />
          <SimpleGrid cols={2}>
            <NumberInput
              size="xs"
              label="3. Minimum child rows per parent"
              min={0}
              value={minCount}
              onChange={setMinCount}
            />
            <NumberInput
              size="xs"
              label="Maximum child rows per parent"
              min={0}
              value={maxCount}
              onChange={setMaxCount}
            />
          </SimpleGrid>
        </>
      )}

      {wizardKind === 'lifecycle' && (
        <>
          <SimpleGrid cols={2}>
            <Select
              size="xs"
              label="Sequence # Column (opt)"
              clearable
              data={tableColOptions}
              value={seqCol}
              onChange={setSeqCol}
            />
            <Select
              size="xs"
              label="Event Date Column (opt)"
              clearable
              data={dateColOptions}
              value={dateCol}
              onChange={setDateCol}
            />
            <Select
              size="xs"
              label="Start Anchor Date on Parent (opt)"
              clearable
              data={parentDateColOptions}
              value={anchorCol}
              onChange={setAnchorCol}
            />
            <Select
              size="xs"
              label="Event Type / Status Column"
              clearable
              data={tableColOptions}
              value={typeCol}
              onChange={setTypeCol}
            />
          </SimpleGrid>
          <SimpleGrid cols={3}>
            <TextInput
              size="xs"
              label="Step 1 (Always 1st)"
              value={step1Val}
              onChange={(e) => setStep1Val(e.currentTarget.value)}
            />
            <TextInput
              size="xs"
              label="Step 2 (0–3×, opt)"
              value={step2Val}
              onChange={(e) => setStep2Val(e.currentTarget.value)}
            />
            <TextInput
              size="xs"
              label="Step 3 (Final, opt)"
              value={step3Val}
              onChange={(e) => setStep3Val(e.currentTarget.value)}
            />
          </SimpleGrid>
        </>
      )}

      {wizardKind === 'split' && (
        <SimpleGrid cols={3}>
          <Select
            size="xs"
            label="Number Column to Split"
            data={numericColOptions}
            value={splitCol}
            onChange={setSplitCol}
          />
          <Select
            size="xs"
            label="How Should Numbers Add Up?"
            data={[
              { value: 'PARTITION', label: 'Split to Exact Total (e.g. 100%)' },
              { value: 'BALANCED_PAIRS', label: 'Double-Entry Balance (Debits = Credits)' },
            ]}
            value={splitMode}
            onChange={(v) => setSplitMode((v as 'PARTITION' | 'BALANCED_PAIRS') || 'PARTITION')}
          />
          <NumberInput
            size="xs"
            label="Exact Total per Parent"
            value={splitTotal}
            onChange={setSplitTotal}
            disabled={splitMode === 'BALANCED_PAIRS'}
          />
        </SimpleGrid>
      )}

      {wizardKind === 'xor' && (
        <>
          <MultiSelect
            size="xs"
            label="Nullable Columns to Choose Between (pick 2+)"
            data={nullableColOptions}
            value={multiCols}
            onChange={setMultiCols}
          />
          <Switch
            size="xs"
            label="Must Fill Exactly One (Required — leave Off to allow all NULL sometimes)"
            checked={xorRequired}
            onChange={(e) => setXorRequired(e.currentTarget.checked)}
          />
        </>
      )}

      {wizardKind === 'unique' && (
        <>
          <MultiSelect
            size="xs"
            label="Columns That Cannot Repeat Together"
            data={tableColOptions}
            value={multiCols}
            onChange={setMultiCols}
          />
          <VisualConditionBuilder
            variable="row"
            columns={tableColOptions}
            value={condWhen}
            onChange={setCondWhen}
            label="Only Apply When Row Matches (leave blank for all rows)"
            placeholderValue="e.g. ACTIVE"
          />
        </>
      )}

      {wizardKind === 'state-machine' && (
        <>
          <SimpleGrid cols={2}>
            <Select size="xs" label="Status Column" data={tableColOptions} value={typeCol} onChange={setTypeCol} />
            <Select
              size="xs"
              label="Sequence # Column (opt)"
              clearable
              data={tableColOptions}
              value={seqCol}
              onChange={setSeqCol}
            />
            <Select
              size="xs"
              label="Event Date Column (opt)"
              clearable
              data={dateColOptions}
              value={dateCol}
              onChange={setDateCol}
            />
            <Select
              size="xs"
              label="Start Dates From Parent (opt)"
              clearable
              data={parentDateColOptions}
              value={anchorCol}
              onChange={setAnchorCol}
            />
          </SimpleGrid>
          <SimpleGrid cols={4}>
            <TextInput
              size="xs"
              label="Starting Status"
              value={wizSmInit}
              onChange={(e) => setWizSmInit(e.currentTarget.value)}
            />
            <TextInput
              size="xs"
              label="Middle / Review Status"
              value={wizSmMid}
              onChange={(e) => setWizSmMid(e.currentTarget.value)}
            />
            <TextInput
              size="xs"
              label="Outcome A (70%, End)"
              value={wizSmAccept}
              onChange={(e) => setWizSmAccept(e.currentTarget.value)}
            />
            <TextInput
              size="xs"
              label="Outcome B (30%, End)"
              value={wizSmReject}
              onChange={(e) => setWizSmReject(e.currentTarget.value)}
            />
          </SimpleGrid>
          <Text size="11px" c="dimmed">
            Creates a starter 4-status branching flow you can customize with appeal loops, weights, and parent guards
            via <strong>Edit Rule</strong>.
          </Text>
        </>
      )}

      {wizardKind === 'scoped-fk' && (
        <SimpleGrid cols={2}>
          <Select
            size="xs"
            label="Foreign Key Column to Restrict"
            data={externalParentFks.map((fk) => ({
              value: fk.sourceColumns[0],
              label: `${fk.sourceColumns.join(', ')} → ${fk.targetTable.name}`,
            }))}
            value={wizSfkFkCol}
            onChange={(v) => {
              setWizSfkFkCol(v);
              setWizSfkMatchCol(null);
            }}
          />
          <Select
            size="xs"
            label="Owner Column on Target Table"
            data={wizScopedTargetCols}
            value={wizSfkMatchCol}
            onChange={setWizSfkMatchCol}
            disabled={!wizSfkFkCol}
          />
          <Select
            size="xs"
            label="Matching Owner Column on This Table"
            data={tableColOptions}
            value={wizSfkLocalCol}
            onChange={setWizSfkLocalCol}
          />
          <Select
            size="xs"
            label="If Owner Has No Matching Record"
            data={[
              { value: 'NULL_IF_NULLABLE', label: 'Leave NULL (if nullable)' },
              { value: 'ANY_PARENT', label: 'Fallback to any parent' },
              { value: 'ERROR', label: 'Fail run strictly' },
            ]}
            value={wizSfkFallback}
            onChange={(v) => setWizSfkFallback((v as ScopedFkFallbackPolicy) || 'NULL_IF_NULLABLE')}
          />
        </SimpleGrid>
      )}

      {wizardKind === 'intervals' && (
        <>
          <SimpleGrid cols={2}>
            <Select
              size="xs"
              label="Start Date Column"
              data={dateColOptions}
              value={wizNrStartCol}
              onChange={setWizNrStartCol}
            />
            <Select
              size="xs"
              label="End Date Column"
              data={dateColOptions}
              value={wizNrEndCol}
              onChange={setWizNrEndCol}
            />
            <MultiSelect
              size="xs"
              label="No Overlap Per (opt — blank = per parent)"
              data={tableColOptions}
              value={multiCols}
              onChange={setMultiCols}
            />
            <Select
              size="xs"
              label="Earliest Start Date on Parent (opt)"
              clearable
              data={parentDateColOptions}
              value={anchorCol}
              onChange={setAnchorCol}
            />
          </SimpleGrid>
          <SimpleGrid cols={3}>
            <NumberInput size="xs" label="Min Duration (days)" min={0} value={wizNrDurMin} onChange={setWizNrDurMin} />
            <NumberInput size="xs" label="Max Duration (days)" min={0} value={wizNrDurMax} onChange={setWizNrDurMax} />
            <NumberInput
              size="xs"
              label="Max Allowed at Same Time"
              min={1}
              max={100}
              value={wizNrMaxConc}
              onChange={setWizNrMaxConc}
            />
          </SimpleGrid>
          <Switch
            size="xs"
            label="Back-to-back (no gap days — next starts right after previous ends)"
            checked={wizNrContiguous}
            onChange={(e) => setWizNrContiguous(e.currentTarget.checked)}
          />
        </>
      )}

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

export function RuleWizardModal({
  opened,
  wizardKind,
  sessionKey,
  tables,
  tableByKey,
  config,
  onConfigChange,
  onClose,
}: RuleWizardModalProps) {
  const guideId = (wizardKind === 'split' ? 'splits' : wizardKind) as RuleGuideId;
  return (
    <Modal
      opened={opened}
      onClose={onClose}
      title={
        <Group gap="xs">
          <Plus size={16} />
          <Text fw={700} size="sm">
            New Rule: {RULE_GUIDE_META[guideId].title}
          </Text>
          <RuleExamplePopover ruleId={guideId} size="sm" />
        </Group>
      }
      size="lg"
    >
      <RuleWizardForm
        key={`${wizardKind}-${sessionKey}`}
        wizardKind={wizardKind}
        tables={tables}
        tableByKey={tableByKey}
        config={config}
        onConfigChange={onConfigChange}
        onClose={onClose}
      />
    </Modal>
  );
}
