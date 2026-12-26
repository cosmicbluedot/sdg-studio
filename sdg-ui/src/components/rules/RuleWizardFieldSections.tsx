import { MultiSelect, NumberInput, Select, SimpleGrid, Switch, Text, TextInput } from '@mantine/core';
import type { ForeignKeyDef, ScopedFkFallbackPolicy } from '../../types';
import { type ParentColumnSource, VisualConditionBuilder } from '../VisualConditionBuilder';
import type { WizardRuleKind } from './ruleOverviewSummaries';

export interface RuleWizardFieldSectionsProps {
  wizardKind: WizardRuleKind;
  parentColOptions: string[];
  wizardParentSources: ParentColumnSource[];
  tableColOptions: string[];
  nullableColOptions: string[];
  numericColOptions: string[];
  dateColOptions: string[];
  parentDateColOptions: string[];
  externalParentFks: ForeignKeyDef[];
  wizScopedTargetCols: string[];
  condWhen: string;
  setCondWhen: (v: string) => void;
  minCount: number | string;
  setMinCount: (v: number | string) => void;
  maxCount: number | string;
  setMaxCount: (v: number | string) => void;
  seqCol: string | null;
  setSeqCol: (v: string | null) => void;
  dateCol: string | null;
  setDateCol: (v: string | null) => void;
  anchorCol: string | null;
  setAnchorCol: (v: string | null) => void;
  typeCol: string | null;
  setTypeCol: (v: string | null) => void;
  step1Val: string;
  setStep1Val: (v: string) => void;
  step2Val: string;
  setStep2Val: (v: string) => void;
  step3Val: string;
  setStep3Val: (v: string) => void;
  splitCol: string | null;
  setSplitCol: (v: string | null) => void;
  splitTotal: number | string;
  setSplitTotal: (v: number | string) => void;
  splitMode: 'PARTITION' | 'BALANCED_PAIRS';
  setSplitMode: (v: 'PARTITION' | 'BALANCED_PAIRS') => void;
  multiCols: string[];
  setMultiCols: (v: string[]) => void;
  xorRequired: boolean;
  setXorRequired: (v: boolean) => void;
  wizSfkFkCol: string | null;
  setWizSfkFkCol: (v: string | null) => void;
  wizSfkMatchCol: string | null;
  setWizSfkMatchCol: (v: string | null) => void;
  wizSfkLocalCol: string | null;
  setWizSfkLocalCol: (v: string | null) => void;
  wizSfkFallback: ScopedFkFallbackPolicy;
  setWizSfkFallback: (v: ScopedFkFallbackPolicy) => void;
  wizSmInit: string;
  setWizSmInit: (v: string) => void;
  wizSmMid: string;
  setWizSmMid: (v: string) => void;
  wizSmAccept: string;
  setWizSmAccept: (v: string) => void;
  wizSmReject: string;
  setWizSmReject: (v: string) => void;
  wizNrStartCol: string | null;
  setWizNrStartCol: (v: string | null) => void;
  wizNrEndCol: string | null;
  setWizNrEndCol: (v: string | null) => void;
  wizNrDurMin: number | string;
  setWizNrDurMin: (v: number | string) => void;
  wizNrDurMax: number | string;
  setWizNrDurMax: (v: number | string) => void;
  wizNrContiguous: boolean;
  setWizNrContiguous: (v: boolean) => void;
  wizNrMaxConc: number | string;
  setWizNrMaxConc: (v: number | string) => void;
}

export function RuleWizardFieldSections(p: RuleWizardFieldSectionsProps) {
  const { wizardKind } = p;

  if (wizardKind === 'cardinality') {
    return (
      <>
        <VisualConditionBuilder
          variable="parent"
          columns={p.parentColOptions}
          parentSources={p.wizardParentSources}
          value={p.condWhen}
          onChange={p.setCondWhen}
          label="2. When parent row matches"
        />
        <SimpleGrid cols={2}>
          <NumberInput
            size="xs"
            label="3. Minimum child rows per parent"
            min={0}
            value={p.minCount}
            onChange={p.setMinCount}
          />
          <NumberInput
            size="xs"
            label="Maximum child rows per parent"
            min={0}
            value={p.maxCount}
            onChange={p.setMaxCount}
          />
        </SimpleGrid>
      </>
    );
  }

  if (wizardKind === 'lifecycle') {
    return (
      <>
        <SimpleGrid cols={2}>
          <Select
            size="xs"
            label="Sequence # Column (opt)"
            clearable
            data={p.tableColOptions}
            value={p.seqCol}
            onChange={p.setSeqCol}
          />
          <Select
            size="xs"
            label="Event Date Column (opt)"
            clearable
            data={p.dateColOptions}
            value={p.dateCol}
            onChange={p.setDateCol}
          />
          <Select
            size="xs"
            label="Start Anchor Date on Parent (opt)"
            clearable
            data={p.parentDateColOptions}
            value={p.anchorCol}
            onChange={p.setAnchorCol}
          />
          <Select
            size="xs"
            label="Event Type / Status Column"
            clearable
            data={p.tableColOptions}
            value={p.typeCol}
            onChange={p.setTypeCol}
          />
        </SimpleGrid>
        <SimpleGrid cols={3}>
          <TextInput
            size="xs"
            label="Step 1 (Always 1st)"
            value={p.step1Val}
            onChange={(e) => p.setStep1Val(e.currentTarget.value)}
          />
          <TextInput
            size="xs"
            label="Step 2 (0–3×, opt)"
            value={p.step2Val}
            onChange={(e) => p.setStep2Val(e.currentTarget.value)}
          />
          <TextInput
            size="xs"
            label="Step 3 (Final, opt)"
            value={p.step3Val}
            onChange={(e) => p.setStep3Val(e.currentTarget.value)}
          />
        </SimpleGrid>
      </>
    );
  }

  if (wizardKind === 'split') {
    return (
      <SimpleGrid cols={3}>
        <Select
          size="xs"
          label="Number Column to Split"
          data={p.numericColOptions}
          value={p.splitCol}
          onChange={p.setSplitCol}
        />
        <Select
          size="xs"
          label="How Should Numbers Add Up?"
          data={[
            { value: 'PARTITION', label: 'Split to Exact Total (e.g. 100%)' },
            { value: 'BALANCED_PAIRS', label: 'Double-Entry Balance (Debits = Credits)' },
          ]}
          value={p.splitMode}
          onChange={(v) => p.setSplitMode((v as 'PARTITION' | 'BALANCED_PAIRS') || 'PARTITION')}
        />
        <NumberInput
          size="xs"
          label="Exact Total per Parent"
          value={p.splitTotal}
          onChange={p.setSplitTotal}
          disabled={p.splitMode === 'BALANCED_PAIRS'}
        />
      </SimpleGrid>
    );
  }

  if (wizardKind === 'xor') {
    return (
      <>
        <MultiSelect
          size="xs"
          label="Nullable Columns to Choose Between (pick 2+)"
          data={p.nullableColOptions}
          value={p.multiCols}
          onChange={p.setMultiCols}
        />
        <Switch
          size="xs"
          label="Must Fill Exactly One (Required — leave Off to allow all NULL sometimes)"
          checked={p.xorRequired}
          onChange={(e) => p.setXorRequired(e.currentTarget.checked)}
        />
      </>
    );
  }

  if (wizardKind === 'unique') {
    return (
      <>
        <MultiSelect
          size="xs"
          label="Columns That Cannot Repeat Together"
          data={p.tableColOptions}
          value={p.multiCols}
          onChange={p.setMultiCols}
        />
        <VisualConditionBuilder
          variable="row"
          columns={p.tableColOptions}
          value={p.condWhen}
          onChange={p.setCondWhen}
          label="Only Apply When Row Matches (leave blank for all rows)"
          placeholderValue="e.g. ACTIVE"
        />
      </>
    );
  }

  if (wizardKind === 'state-machine') {
    return (
      <>
        <SimpleGrid cols={2}>
          <Select size="xs" label="Status Column" data={p.tableColOptions} value={p.typeCol} onChange={p.setTypeCol} />
          <Select
            size="xs"
            label="Sequence # Column (opt)"
            clearable
            data={p.tableColOptions}
            value={p.seqCol}
            onChange={p.setSeqCol}
          />
          <Select
            size="xs"
            label="Event Date Column (opt)"
            clearable
            data={p.dateColOptions}
            value={p.dateCol}
            onChange={p.setDateCol}
          />
          <Select
            size="xs"
            label="Start Dates From Parent (opt)"
            clearable
            data={p.parentDateColOptions}
            value={p.anchorCol}
            onChange={p.setAnchorCol}
          />
        </SimpleGrid>
        <SimpleGrid cols={4}>
          <TextInput
            size="xs"
            label="Starting Status"
            value={p.wizSmInit}
            onChange={(e) => p.setWizSmInit(e.currentTarget.value)}
          />
          <TextInput
            size="xs"
            label="Middle / Review Status"
            value={p.wizSmMid}
            onChange={(e) => p.setWizSmMid(e.currentTarget.value)}
          />
          <TextInput
            size="xs"
            label="Outcome A (70%, End)"
            value={p.wizSmAccept}
            onChange={(e) => p.setWizSmAccept(e.currentTarget.value)}
          />
          <TextInput
            size="xs"
            label="Outcome B (30%, End)"
            value={p.wizSmReject}
            onChange={(e) => p.setWizSmReject(e.currentTarget.value)}
          />
        </SimpleGrid>
        <Text size="11px" c="dimmed">
          Creates a starter 4-status branching flow you can customize with appeal loops, weights, and parent guards via{' '}
          <strong>Edit Rule</strong>.
        </Text>
      </>
    );
  }

  if (wizardKind === 'scoped-fk') {
    return (
      <SimpleGrid cols={2}>
        <Select
          size="xs"
          label="Foreign Key Column to Restrict"
          data={p.externalParentFks.map((fk) => ({
            value: fk.sourceColumns[0],
            label: `${fk.sourceColumns.join(', ')} → ${fk.targetTable.name}`,
          }))}
          value={p.wizSfkFkCol}
          onChange={(v) => {
            p.setWizSfkFkCol(v);
            p.setWizSfkMatchCol(null);
          }}
        />
        <Select
          size="xs"
          label="Owner Column on Target Table"
          data={p.wizScopedTargetCols}
          value={p.wizSfkMatchCol}
          onChange={p.setWizSfkMatchCol}
          disabled={!p.wizSfkFkCol}
        />
        <Select
          size="xs"
          label="Matching Owner Column on This Table"
          data={p.tableColOptions}
          value={p.wizSfkLocalCol}
          onChange={p.setWizSfkLocalCol}
        />
        <Select
          size="xs"
          label="If Owner Has No Matching Record"
          data={[
            { value: 'NULL_IF_NULLABLE', label: 'Leave NULL (if nullable)' },
            { value: 'ANY_PARENT', label: 'Fallback to any parent' },
            { value: 'ERROR', label: 'Fail run strictly' },
          ]}
          value={p.wizSfkFallback}
          onChange={(v) => p.setWizSfkFallback((v as ScopedFkFallbackPolicy) || 'NULL_IF_NULLABLE')}
        />
      </SimpleGrid>
    );
  }

  if (wizardKind === 'intervals') {
    return (
      <>
        <SimpleGrid cols={2}>
          <Select
            size="xs"
            label="Start Date Column"
            data={p.dateColOptions}
            value={p.wizNrStartCol}
            onChange={p.setWizNrStartCol}
          />
          <Select
            size="xs"
            label="End Date Column"
            data={p.dateColOptions}
            value={p.wizNrEndCol}
            onChange={p.setWizNrEndCol}
          />
          <MultiSelect
            size="xs"
            label="No Overlap Per (opt — blank = per parent)"
            data={p.tableColOptions}
            value={p.multiCols}
            onChange={p.setMultiCols}
          />
          <Select
            size="xs"
            label="Earliest Start Date on Parent (opt)"
            clearable
            data={p.parentDateColOptions}
            value={p.anchorCol}
            onChange={p.setAnchorCol}
          />
        </SimpleGrid>
        <SimpleGrid cols={3}>
          <NumberInput
            size="xs"
            label="Min Duration (days)"
            min={0}
            value={p.wizNrDurMin}
            onChange={p.setWizNrDurMin}
          />
          <NumberInput
            size="xs"
            label="Max Duration (days)"
            min={0}
            value={p.wizNrDurMax}
            onChange={p.setWizNrDurMax}
          />
          <NumberInput
            size="xs"
            label="Max Allowed at Same Time"
            min={1}
            max={100}
            value={p.wizNrMaxConc}
            onChange={p.setWizNrMaxConc}
          />
        </SimpleGrid>
        <Switch
          size="xs"
          label="Back-to-back (no gap days — next starts right after previous ends)"
          checked={p.wizNrContiguous}
          onChange={(e) => p.setWizNrContiguous(e.currentTarget.checked)}
        />
      </>
    );
  }

  return null;
}
