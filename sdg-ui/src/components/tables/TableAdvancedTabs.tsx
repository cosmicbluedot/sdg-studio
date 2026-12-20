import { type ReactNode, useEffect, useState } from 'react';
import {
  ActionIcon,
  Badge,
  Button,
  FileButton,
  Group,
  NumberInput,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Tabs,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Calculator, FileSpreadsheet, FlaskConical, History, Plus, Trash2, Upload, Users, X } from 'lucide-react';
import { api } from '../../api';
import {
  formatSqlTableName,
  formatTableId,
  type GeneratorType,
  type RollupRuleConfig,
  type TableConfig,
  type TableDef,
} from '../../types';
import { EmptyState } from '../ui/EmptyState';
import { withStableKeys } from '../../utils/listKeys';

interface BaseTabProps {
  tableCfg: TableConfig;
  allColNames: string[];
  canEdit: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
}

function RuleListRow({
  canEdit,
  removeLabel,
  onRemove,
  children,
}: {
  canEdit: boolean;
  removeLabel?: string;
  onRemove: () => void;
  children: ReactNode;
}) {
  return (
    <Group justify="space-between" px="sm" py={6} style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}>
      {children}
      {canEdit && (
        <ActionIcon
          className="sdg-danger-hover"
          size="sm"
          variant="subtle"
          color="gray"
          aria-label={removeLabel}
          onClick={onRemove}
        >
          <Trash2 size={14} />
        </ActionIcon>
      )}
    </Group>
  );
}

interface PresetsTabProps extends BaseTabProps {
  onSwitchToLookups: () => void;
}

export function PresetsTab({
  tableCfg,
  allColNames,
  canEdit,
  onUpdateTableConfig,
  onSwitchToLookups,
}: PresetsTabProps) {
  const [showAddGroupForm, setShowAddGroupForm] = useState(false);
  const [newGroupType, setNewGroupType] = useState<'PERSON_EMAIL' | 'US_ADDRESS'>('PERSON_EMAIL');
  const [grpFirst, setGrpFirst] = useState<string | null>(null);
  const [grpLast, setGrpLast] = useState<string | null>(null);
  const [grpEmail, setGrpEmail] = useState<string | null>(null);
  const [grpStreet, setGrpStreet] = useState<string | null>(null);
  const [grpCity, setGrpCity] = useState<string | null>(null);
  const [grpState, setGrpState] = useState<string | null>(null);
  const [grpZip, setGrpZip] = useState<string | null>(null);

  function handleAddCorrelatedGroup() {
    const cols: Record<string, string> = {};
    if (newGroupType === 'PERSON_EMAIL') {
      if (grpFirst) cols.firstName = grpFirst;
      if (grpLast) cols.lastName = grpLast;
      if (grpEmail) cols.email = grpEmail;
    } else {
      if (grpStreet) cols.street = grpStreet;
      if (grpCity) cols.city = grpCity;
      if (grpState) cols.state = grpState;
      if (grpZip) cols.zip = grpZip;
    }
    if (Object.keys(cols).length < 2) {
      notifications.show({
        title: 'Pick at least 2 columns',
        message: 'A correlated group links 2 or more columns together.',
        color: 'orange',
      });
      return;
    }
    onUpdateTableConfig({
      correlatedGroups: [...(tableCfg.correlatedGroups ?? []), { type: newGroupType, columns: cols }],
    });
    setGrpFirst(null);
    setGrpLast(null);
    setGrpEmail(null);
    setGrpStreet(null);
    setGrpCity(null);
    setGrpState(null);
    setGrpZip(null);
    setShowAddGroupForm(false);
  }

  const groups = tableCfg.correlatedGroups ?? [];

  return (
    <Stack gap="sm">
      <Group justify="space-between" align="center" wrap="wrap" gap="xs">
        <Text size="xs" c="dimmed" style={{ flex: 1, minWidth: 240 }}>
          Built-in smart tuple generators: matching person names + emails (<code>PERSON_EMAIL</code>) or state-accurate
          US cities &amp; ZIP codes (<code>US_ADDRESS</code>). Need your own custom domain columns?
        </Text>
        <Button
          size="compact-xs"
          variant="subtle"
          color="gray"
          leftSection={<FileSpreadsheet size={12} />}
          onClick={onSwitchToLookups}
        >
          Use Custom Lookup CSVs →
        </Button>
      </Group>

      {withStableKeys(groups, (g) => `${g.type}|${JSON.stringify(g.columns ?? {})}`).map(
        ({ item: g, key, index: idx }) => (
          <RuleListRow
            key={key}
            canEdit={canEdit}
            removeLabel="Remove preset"
            onRemove={() => onUpdateTableConfig({ correlatedGroups: groups.filter((_, i) => i !== idx) })}
          >
            <Group gap="xs">
              <Badge size="xs" color="indigo" variant="light">
                {g.type}
              </Badge>
              <Text size="xs" ff="monospace">
                {Object.entries(g.columns ?? {})
                  .map(([k, v]) => `${k} → ${v}`)
                  .join(' · ')}
              </Text>
            </Group>
          </RuleListRow>
        )
      )}

      {!canEdit ? (
        groups.length === 0 && (
          <Text size="xs" c="dimmed" fs="italic">
            No built-in presets configured on this table.
          </Text>
        )
      ) : groups.length > 0 && !showAddGroupForm ? (
        <Group justify="flex-start">
          <Tooltip
            label="Add another preset if this table has multiple addresses (e.g. billing + shipping) or multiple contacts"
            withArrow
          >
            <Button
              size="xs"
              variant="light"
              leftSection={<Plus size={13} />}
              onClick={() => setShowAddGroupForm(true)}
            >
              Add Another Built-in Preset
            </Button>
          </Tooltip>
        </Group>
      ) : (
        <Group
          align="flex-end"
          gap="xs"
          wrap="wrap"
          p={groups.length > 0 ? 'xs' : 0}
          style={groups.length > 0 ? { border: '1px dashed var(--sdg-border)', borderRadius: 8 } : undefined}
        >
          <Select
            size="xs"
            label="Built-in Preset"
            w={190}
            data={[
              { value: 'PERSON_EMAIL', label: 'Person + Email' },
              { value: 'US_ADDRESS', label: 'US City / State / ZIP' },
            ]}
            value={newGroupType}
            onChange={(v) => setNewGroupType((v as 'PERSON_EMAIL' | 'US_ADDRESS') ?? 'PERSON_EMAIL')}
          />
          {newGroupType === 'PERSON_EMAIL' ? (
            <>
              <Select
                size="xs"
                label="First Name"
                w={140}
                clearable
                data={allColNames}
                value={grpFirst}
                onChange={setGrpFirst}
              />
              <Select
                size="xs"
                label="Last Name"
                w={140}
                clearable
                data={allColNames}
                value={grpLast}
                onChange={setGrpLast}
              />
              <Select
                size="xs"
                label="Email"
                w={140}
                clearable
                data={allColNames}
                value={grpEmail}
                onChange={setGrpEmail}
              />
            </>
          ) : (
            <>
              <Select
                size="xs"
                label="Street (opt)"
                w={130}
                clearable
                data={allColNames}
                value={grpStreet}
                onChange={setGrpStreet}
              />
              <Select
                size="xs"
                label="City"
                w={130}
                clearable
                data={allColNames}
                value={grpCity}
                onChange={setGrpCity}
              />
              <Select
                size="xs"
                label="State"
                w={130}
                clearable
                data={allColNames}
                value={grpState}
                onChange={setGrpState}
              />
              <Select size="xs" label="ZIP" w={130} clearable data={allColNames} value={grpZip} onChange={setGrpZip} />
            </>
          )}
          <Button size="xs" variant="light" leftSection={<Plus size={13} />} onClick={handleAddCorrelatedGroup}>
            Add Preset
          </Button>
          {groups.length > 0 && (
            <Button size="xs" variant="subtle" color="gray" onClick={() => setShowAddGroupForm(false)}>
              Cancel
            </Button>
          )}
        </Group>
      )}
    </Stack>
  );
}

interface LookupsTabProps extends BaseTabProps {
  workspace: string;
}

export function LookupsTab({ workspace, tableCfg, allColNames, canEdit, onUpdateTableConfig }: LookupsTabProps) {
  const [lookupFile, setLookupFile] = useState('');
  const [lookupHeaders, setLookupHeaders] = useState<string[]>([]);
  const [lookupMapping, setLookupMapping] = useState<Record<string, string>>({});
  const [lookupWeightCol, setLookupWeightCol] = useState<string | null>(null);
  const [lookupMapTableCol, setLookupMapTableCol] = useState<string | null>(null);
  const [lookupMapCsvCol, setLookupMapCsvCol] = useState<string | null>(null);

  const lookupGroups = tableCfg.lookupGroups ?? [];

  async function handleUploadLookupCsv(file: File | null) {
    if (!file) return;
    try {
      const res = await api.uploadSeedFile(workspace, file);
      setLookupFile(res.seedFile);
      const cleanHeaders = Array.from(new Set((res.headers ?? []).map((h) => h.trim()).filter(Boolean)));
      setLookupHeaders(cleanHeaders);
      setLookupMapping({});
      setLookupWeightCol(null);
      setLookupMapTableCol(null);
      setLookupMapCsvCol(null);
      notifications.show({
        title: 'Lookup CSV uploaded',
        message: `${res.seedFile} (${cleanHeaders.length} CSV headers detected — map them to DB columns below)`,
        color: 'teal',
      });
    } catch (e) {
      notifications.show({ title: 'Upload failed', message: String(e), color: 'red' });
    }
  }

  return (
    <Stack gap="sm">
      <Text size="xs" c="dimmed">
        Upload any reference CSV (e.g. <code>offices.csv</code>, <code>plans.csv</code>, or <code>gl_codes.csv</code>)
        to correlate your own columns. CSV headers <strong>do not</strong> need to match your DB column names — pick
        each DB column and the CSV header it should read from below.
      </Text>
      {withStableKeys(lookupGroups, (lg) => `${lg.csvFile}|${JSON.stringify(lg.columnMapping ?? {})}`).map(
        ({ item: lg, key, index: idx }) => (
          <RuleListRow
            key={key}
            canEdit={canEdit}
            removeLabel="Remove lookup CSV group"
            onRemove={() => onUpdateTableConfig({ lookupGroups: lookupGroups.filter((_, i) => i !== idx) })}
          >
            <Group gap="xs" wrap="wrap">
              <Badge size="xs" color="gray" variant="filled">
                {lg.csvFile}
              </Badge>
              <Text size="xs" ff="monospace">
                {Object.entries(lg.columnMapping ?? {})
                  .map(([tcCol, csvHdr]) => `${tcCol} ← ${csvHdr}`)
                  .join(' · ')}
              </Text>
              {lg.weightColumn && (
                <Badge size="xs" color="gray" variant="outline">
                  weight: {lg.weightColumn}
                </Badge>
              )}
            </Group>
          </RuleListRow>
        )
      )}

      {!canEdit ? (
        lookupGroups.length === 0 && (
          <Text size="xs" c="dimmed" fs="italic">
            No custom lookup CSVs configured on this table.
          </Text>
        )
      ) : (
        <>
          <Group align="flex-end" gap="xs" wrap="wrap">
            <TextInput
              size="xs"
              label="Lookup CSV File"
              placeholder="offices.csv"
              w={180}
              value={lookupFile}
              onChange={(e) => setLookupFile(e.currentTarget.value)}
            />
            <FileButton accept=".csv,text/csv" onChange={handleUploadLookupCsv}>
              {(props) => (
                <Button {...props} size="xs" variant="light" leftSection={<Upload size={13} />}>
                  Upload Lookup CSV
                </Button>
              )}
            </FileButton>
            {lookupHeaders.length > 0 && (
              <Select
                size="xs"
                label="Weight Column (opt)"
                w={160}
                clearable
                data={lookupHeaders}
                value={lookupWeightCol}
                onChange={setLookupWeightCol}
              />
            )}
          </Group>

          {lookupFile && (
            <Stack gap={6} p="xs" style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}>
              <Group align="flex-end" gap="xs" wrap="wrap">
                <Select
                  size="xs"
                  label="DB Table Column"
                  placeholder="Pick DB column"
                  w={170}
                  data={allColNames}
                  value={lookupMapTableCol}
                  onChange={setLookupMapTableCol}
                />
                {lookupHeaders.length > 0 ? (
                  <Select
                    size="xs"
                    label="CSV Header (from file)"
                    placeholder="Pick CSV header"
                    w={170}
                    data={lookupHeaders}
                    value={lookupMapCsvCol}
                    onChange={setLookupMapCsvCol}
                  />
                ) : (
                  <TextInput
                    size="xs"
                    label="CSV Header (from file)"
                    w={170}
                    placeholder="e.g. OfficeCity"
                    value={lookupMapCsvCol ?? ''}
                    onChange={(e) => setLookupMapCsvCol(e.currentTarget.value)}
                  />
                )}
                <Button
                  size="xs"
                  variant="default"
                  disabled={!lookupMapTableCol || !lookupMapCsvCol}
                  onClick={() => {
                    if (!lookupMapTableCol || !lookupMapCsvCol) return;
                    setLookupMapping((prev) => ({ ...prev, [lookupMapTableCol]: lookupMapCsvCol }));
                    setLookupMapTableCol(null);
                    setLookupMapCsvCol(null);
                  }}
                >
                  Map Column
                </Button>
                <Button
                  size="xs"
                  color="indigo"
                  leftSection={<Plus size={13} />}
                  disabled={Object.keys(lookupMapping).length === 0}
                  onClick={() => {
                    onUpdateTableConfig({
                      lookupGroups: [
                        ...lookupGroups,
                        {
                          csvFile: lookupFile.trim(),
                          columnMapping: lookupMapping,
                          weightColumn: lookupWeightCol || undefined,
                        },
                      ],
                    });
                    setLookupMapping({});
                    setLookupWeightCol(null);
                  }}
                >
                  Save Lookup Group
                </Button>
              </Group>
              {Object.keys(lookupMapping).length > 0 && (
                <Group gap={6} wrap="wrap">
                  {Object.entries(lookupMapping).map(([k, v]) => (
                    <Badge
                      key={k}
                      size="xs"
                      color="gray"
                      variant="light"
                      rightSection={
                        <ActionIcon
                          size={12}
                          variant="transparent"
                          color="gray"
                          aria-label={`Remove ${k} mapping`}
                          onClick={() =>
                            setLookupMapping((prev) => {
                              const next = { ...prev };
                              delete next[k];
                              return next;
                            })
                          }
                        >
                          <X size={10} />
                        </ActionIcon>
                      }
                    >
                      {k} ← {v}
                    </Badge>
                  ))}
                </Group>
              )}
            </Stack>
          )}
        </>
      )}
    </Stack>
  );
}

interface Scd2TabProps extends BaseTabProps {
  table: TableDef;
}

export function Scd2Tab({ table, tableCfg, allColNames, canEdit, onUpdateTableConfig }: Scd2TabProps) {
  const dateCols = table.columns
    .filter((c) => c.logicalType === 'DATE' || c.logicalType === 'TIMESTAMP')
    .map((c) => c.name);
  const scd2 = tableCfg.scd2;
  const patchScd2 = (patch: Partial<NonNullable<TableConfig['scd2']>>) =>
    onUpdateTableConfig({ scd2: { ...scd2!, ...patch } });

  return (
    <fieldset disabled={!canEdit} style={{ border: 0, padding: 0, margin: 0, minWidth: 0 }}>
      <Stack gap="sm">
        <Group justify="space-between" align="center">
          <Text size="xs" c="dimmed">
            Generate non-overlapping Slowly Changing Dimension (SCD Type 2) effective-dated history chains per entity,
            with <code>9999-12-31</code> and current flag on the latest version.
          </Text>
          <Switch
            size="xs"
            label="Enable SCD Type 2"
            checked={scd2 != null}
            onChange={(e) => {
              if (e.currentTarget.checked) {
                onUpdateTableConfig({
                  scd2: {
                    entityKeyColumn: allColNames[0],
                    effectiveDateColumn: dateCols[0] ?? '',
                    expirationDateColumn: dateCols[1] ?? dateCols[0] ?? '',
                    openEndDate: '9999-12-31',
                    minVersions: 2,
                    maxVersions: 4,
                    startDate: 'TODAY-2y',
                    currentFlagTrue: 'Y',
                    currentFlagFalse: 'N',
                  },
                });
              } else {
                onUpdateTableConfig({ scd2: undefined });
              }
            }}
          />
        </Group>

        {scd2 && (
          <SimpleGrid cols={{ base: 1, sm: 2, md: 3 }} spacing="xs">
            <Select
              size="xs"
              label="Entity Key Column (shared across versions)"
              clearable
              data={allColNames}
              value={scd2.entityKeyColumn ?? null}
              onChange={(v) => patchScd2({ entityKeyColumn: v ?? undefined })}
            />
            <Select
              size="xs"
              label="Effective Date Column"
              data={dateCols}
              value={scd2.effectiveDateColumn || null}
              onChange={(v) => patchScd2({ effectiveDateColumn: v ?? '' })}
            />
            <Select
              size="xs"
              label="Expiration Date Column"
              data={dateCols}
              value={scd2.expirationDateColumn || null}
              onChange={(v) => patchScd2({ expirationDateColumn: v ?? '' })}
            />
            <Select
              size="xs"
              label="Current Flag Column (optional)"
              clearable
              data={allColNames}
              value={scd2.currentFlagColumn ?? null}
              onChange={(v) => patchScd2({ currentFlagColumn: v ?? undefined })}
            />
            <TextInput
              size="xs"
              label="Open End Date"
              ff="monospace"
              value={scd2.openEndDate ?? '9999-12-31'}
              onChange={(e) => patchScd2({ openEndDate: e.currentTarget.value })}
            />
            <TextInput
              size="xs"
              label="History Start Date"
              ff="monospace"
              value={scd2.startDate ?? 'TODAY-2y'}
              onChange={(e) => patchScd2({ startDate: e.currentTarget.value })}
            />
            <NumberInput
              size="xs"
              label="Min Versions / Entity"
              min={1}
              max={20}
              value={scd2.minVersions ?? 2}
              onChange={(v) => patchScd2({ minVersions: Number(v) || 1 })}
            />
            <NumberInput
              size="xs"
              label="Max Versions / Entity"
              min={1}
              max={20}
              value={scd2.maxVersions ?? 4}
              onChange={(v) => patchScd2({ maxVersions: Number(v) || 2 })}
            />
            <Group grow>
              <TextInput
                size="xs"
                label="Current = True"
                value={scd2.currentFlagTrue ?? 'Y'}
                onChange={(e) => patchScd2({ currentFlagTrue: e.currentTarget.value })}
              />
              <TextInput
                size="xs"
                label="Current = False"
                value={scd2.currentFlagFalse ?? 'N'}
                onChange={(e) => patchScd2({ currentFlagFalse: e.currentTarget.value })}
              />
            </Group>
          </SimpleGrid>
        )}
      </Stack>
    </fieldset>
  );
}

interface RollupsTabProps extends BaseTabProps {
  table: TableDef;
  tableKey: string;
  childTables: TableDef[];
}

export function RollupsTab({
  table,
  tableKey,
  tableCfg,
  allColNames,
  childTables,
  canEdit,
  onUpdateTableConfig,
}: RollupsTabProps) {
  const [showAddRollupForm, setShowAddRollupForm] = useState(false);
  const [newRollupTarget, setNewRollupTarget] = useState<string | null>(null);
  const [newRollupFn, setNewRollupFn] = useState<RollupRuleConfig['function']>('SUM');
  const [newRollupChild, setNewRollupChild] = useState<string | null>(null);
  const [newRollupChildCol, setNewRollupChildCol] = useState<string | null>(null);
  const [newRollupWhere, setNewRollupWhere] = useState('');
  const [newRollupOrderBy, setNewRollupOrderBy] = useState<string | null>(null);

  useEffect(() => {
    if (tableKey) setShowAddRollupForm(false);
  }, [tableKey]);

  const numericTypes = ['DECIMAL', 'DOUBLE', 'INTEGER', 'BIGINT'];
  const numericTargetCols = table.columns
    .filter((c) => !c.identity && !c.computed && !c.temporal && numericTypes.includes(c.logicalType))
    .map((c) => c.name);
  const selectedChildDef = childTables.find((t) => formatTableId(t.id) === newRollupChild) ?? null;
  const numericChildCols = (selectedChildDef?.columns ?? [])
    .filter((c) => numericTypes.includes(c.logicalType))
    .map((c) => c.name);

  function handleAddRollup() {
    if (!newRollupTarget || !newRollupChild) return;
    if (newRollupFn !== 'COUNT' && !newRollupChildCol) return;
    const next: RollupRuleConfig[] = [
      ...(tableCfg.rollups ?? []),
      {
        targetColumn: newRollupTarget,
        childTable: newRollupChild,
        childColumn: newRollupFn === 'COUNT' ? undefined : (newRollupChildCol ?? undefined),
        function: newRollupFn,
        where: newRollupWhere.trim() || undefined,
        orderByColumn: newRollupOrderBy || undefined,
      },
    ];
    onUpdateTableConfig({ rollups: next });
    setNewRollupTarget(null);
    setNewRollupChildCol(null);
    setNewRollupWhere('');
    setNewRollupOrderBy(null);
  }

  const rollups = tableCfg.rollups ?? [];
  const allowAnyCol = ['FIRST', 'LAST', 'MIN', 'MAX'].includes(newRollupFn);

  return (
    <Stack gap="sm">
      <Text size="xs" c="dimmed">
        Automatically update a parent column using <code>SUM</code>, <code>COUNT</code>, <code>MIN</code>,{' '}
        <code>MAX</code>, <code>AVG</code>, <code>FIRST</code>, or <code>LAST</code> of its child rows (with optional{' '}
        <code>WHERE</code> filter, <code>ORDER BY</code> column, and 3-level bottom-up cascading).
      </Text>
      {withStableKeys(rollups, (r) => `${r.targetColumn}|${r.function}|${r.childTable}|${r.childColumn ?? ''}`).map(
        ({ item: r, key, index: idx }) => (
          <RuleListRow
            key={key}
            canEdit={canEdit}
            onRemove={() => onUpdateTableConfig({ rollups: rollups.filter((_, i) => i !== idx) })}
          >
            <Group gap="xs" wrap="wrap">
              <Badge size="xs" color="indigo" variant="filled">
                {r.function}
              </Badge>
              <Text size="xs" ff="monospace" fw={600}>
                {r.targetColumn} = {r.function}({r.childTable}
                {r.childColumn ? `.${r.childColumn}` : '.*'}){r.where ? ` WHERE ${r.where}` : ''}
                {r.orderByColumn ? ` ORDER BY ${r.orderByColumn}` : ''}
              </Text>
            </Group>
          </RuleListRow>
        )
      )}
      {!canEdit ? (
        rollups.length === 0 && (
          <Text size="xs" c="dimmed" fs="italic">
            No parent rollups configured on this table.
          </Text>
        )
      ) : childTables.length === 0 ? (
        <EmptyState
          compact
          icon={<Calculator size={16} />}
          title="No child tables reference this table"
          description="Parent rollups aggregate values from child tables (such as summing line_total into total_amount)."
        />
      ) : rollups.length === 0 && !showAddRollupForm ? (
        <EmptyState
          compact
          icon={<Calculator size={16} />}
          title="No parent rollups configured"
          description="Automatically balance totals, counts, or FIRST/LAST child dates across up to 3 cascading tiers."
          action={
            <Button
              size="xs"
              variant="light"
              leftSection={<Plus size={13} />}
              onClick={() => setShowAddRollupForm(true)}
            >
              Add Parent Rollup
            </Button>
          }
        />
      ) : (
        <Group align="flex-end" gap="xs" wrap="wrap">
          <Select
            size="xs"
            label="Parent Column"
            placeholder="total_amount"
            w={160}
            data={allowAnyCol ? allColNames : numericTargetCols}
            value={newRollupTarget}
            onChange={setNewRollupTarget}
          />
          <Select
            size="xs"
            label="Aggregate"
            w={105}
            data={['SUM', 'COUNT', 'AVG', 'MIN', 'MAX', 'FIRST', 'LAST']}
            value={newRollupFn}
            onChange={(v) => setNewRollupFn((v as RollupRuleConfig['function']) ?? 'SUM')}
          />
          <Select
            size="xs"
            label="Child Table"
            placeholder="Select child table"
            w={200}
            data={childTables.map((t) => ({ value: formatTableId(t.id), label: formatSqlTableName(t.id) }))}
            value={newRollupChild}
            onChange={(v) => {
              setNewRollupChild(v);
              setNewRollupChildCol(null);
              setNewRollupOrderBy(null);
            }}
          />
          {newRollupFn !== 'COUNT' && (
            <Select
              size="xs"
              label="Child Column"
              placeholder="line_total"
              w={145}
              data={allowAnyCol ? (selectedChildDef?.columns.map((c) => c.name) ?? []) : numericChildCols}
              value={newRollupChildCol}
              onChange={setNewRollupChildCol}
              disabled={!selectedChildDef}
            />
          )}
          <TextInput
            size="xs"
            label="Optional WHERE (SpEL)"
            placeholder="#row['event_type'] == 'CLOSED'"
            w={210}
            value={newRollupWhere}
            onChange={(e) => setNewRollupWhere(e.currentTarget.value)}
          />
          {(newRollupFn === 'FIRST' || newRollupFn === 'LAST') && (
            <Select
              size="xs"
              label="Order By Column"
              clearable
              w={140}
              data={selectedChildDef?.columns.map((c) => c.name) ?? []}
              value={newRollupOrderBy}
              onChange={setNewRollupOrderBy}
              disabled={!selectedChildDef}
            />
          )}
          <Button
            size="xs"
            variant="light"
            leftSection={<Plus size={13} />}
            disabled={!newRollupTarget || !newRollupChild || (newRollupFn !== 'COUNT' && !newRollupChildCol)}
            onClick={handleAddRollup}
          >
            Add Rollup
          </Button>
        </Group>
      )}
    </Stack>
  );
}

interface ScenariosTabProps extends BaseTabProps {
  tableKey: string;
}

export function ScenariosTab({ tableKey, tableCfg, allColNames, canEdit, onUpdateTableConfig }: ScenariosTabProps) {
  const [showAddScenarioForm, setShowAddScenarioForm] = useState(false);
  const [scenName, setScenName] = useState('');
  const [scenCount, setScenCount] = useState<number>(10);
  const [scenCol, setScenCol] = useState<string | null>(null);
  const [scenVal, setScenVal] = useState('');

  useEffect(() => {
    if (tableKey) setShowAddScenarioForm(false);
  }, [tableKey]);

  function handleAddScenario() {
    if (!scenName.trim() || !scenCol) return;
    onUpdateTableConfig({
      scenarios: [
        ...(tableCfg.scenarios ?? []),
        {
          name: scenName.trim(),
          count: Math.max(1, scenCount),
          columnOverrides: { [scenCol]: { type: 'CONSTANT' as GeneratorType, constantValue: scenVal } },
        },
      ],
    });
    setScenName('');
    setScenCol(null);
    setScenVal('');
  }

  const scenarios = tableCfg.scenarios ?? [];

  return (
    <Stack gap="sm">
      <Text size="xs" c="dimmed">
        Guarantee a specific number of rows matching targeted QA test personas (e.g., 20 VIP or overdue records).
      </Text>
      {withStableKeys(scenarios, (sc) => `${sc.name}|${sc.count}|${JSON.stringify(sc.columnOverrides ?? {})}`).map(
        ({ item: sc, key, index: idx }) => (
          <RuleListRow
            key={key}
            canEdit={canEdit}
            onRemove={() => onUpdateTableConfig({ scenarios: scenarios.filter((_, i) => i !== idx) })}
          >
            <Group gap="xs">
              <Badge size="xs" color="gray" variant="light">
                {sc.name}
              </Badge>
              <Badge size="xs" color="gray" variant="outline">
                {sc.count} rows
              </Badge>
              <Text size="xs" ff="monospace" c="dimmed">
                {Object.entries(sc.columnOverrides ?? {})
                  .map(([k, v]) => `${k}=${v.constantValue ?? v.type ?? ''}`)
                  .join(', ')}
              </Text>
            </Group>
          </RuleListRow>
        )
      )}

      {!canEdit ? (
        scenarios.length === 0 && (
          <EmptyState
            compact
            icon={<FlaskConical size={16} />}
            title="No QA scenarios configured"
            description="QA scenarios guarantee specific edge-case test personas in every run."
          />
        )
      ) : scenarios.length === 0 && !showAddScenarioForm ? (
        <EmptyState
          compact
          icon={<FlaskConical size={16} />}
          title="No QA scenarios yet"
          description="Guarantee an exact count of targeted records (e.g., 25 delinquent VIPs or overdue invoices) on every run."
          action={
            <Button
              size="xs"
              variant="light"
              leftSection={<Plus size={13} />}
              onClick={() => setShowAddScenarioForm(true)}
            >
              Add QA Scenario
            </Button>
          }
        />
      ) : (
        <Group align="flex-end" gap="xs" wrap="wrap">
          <TextInput
            size="xs"
            label="Scenario Name"
            placeholder="vip_gold_customers"
            w={170}
            value={scenName}
            onChange={(e) => setScenName(e.currentTarget.value)}
          />
          <NumberInput
            size="xs"
            label="Row Count"
            w={90}
            min={1}
            value={scenCount}
            onChange={(v) => setScenCount(Number(v) || 1)}
          />
          <Select size="xs" label="Override Column" w={150} data={allColNames} value={scenCol} onChange={setScenCol} />
          <TextInput
            size="xs"
            label="Fixed Value"
            placeholder="PLATINUM"
            w={140}
            value={scenVal}
            onChange={(e) => setScenVal(e.currentTarget.value)}
          />
          <Button
            size="xs"
            variant="light"
            leftSection={<Plus size={13} />}
            disabled={!scenName.trim() || !scenCol}
            onClick={handleAddScenario}
          >
            Add Scenario
          </Button>
        </Group>
      )}
    </Stack>
  );
}

export function TableAdvancedTabTriggers({ tableCfg }: { tableCfg: TableConfig }) {
  return (
    <>
      <Tabs.Tab value="groups" leftSection={<Users size={14} />}>
        Presets ({(tableCfg.correlatedGroups ?? []).length})
      </Tabs.Tab>
      <Tabs.Tab value="lookups" leftSection={<FileSpreadsheet size={14} />}>
        Lookups ({(tableCfg.lookupGroups ?? []).length})
      </Tabs.Tab>
      <Tabs.Tab value="scd2" leftSection={<History size={14} />}>
        SCD Type 2{tableCfg.scd2 ? ' · On' : ''}
      </Tabs.Tab>
      <Tabs.Tab value="rollups" leftSection={<Calculator size={14} />}>
        Rollups ({(tableCfg.rollups ?? []).length})
      </Tabs.Tab>
      <Tabs.Tab value="scenarios" leftSection={<FlaskConical size={14} />}>
        Scenarios ({(tableCfg.scenarios ?? []).length})
      </Tabs.Tab>
    </>
  );
}

interface TableAdvancedTabPanelsProps extends BaseTabProps {
  workspace: string;
  table: TableDef;
  tableKey: string;
  childTables: TableDef[];
  onSwitchToLookups: () => void;
}

export function TableAdvancedTabPanels({
  workspace,
  table,
  tableKey,
  tableCfg,
  allColNames,
  childTables,
  canEdit,
  onUpdateTableConfig,
  onSwitchToLookups,
}: TableAdvancedTabPanelsProps) {
  const shared = { tableCfg, allColNames, canEdit, onUpdateTableConfig };
  return (
    <>
      <Tabs.Panel value="groups">
        <PresetsTab {...shared} onSwitchToLookups={onSwitchToLookups} />
      </Tabs.Panel>
      <Tabs.Panel value="lookups">
        <LookupsTab {...shared} workspace={workspace} />
      </Tabs.Panel>
      <Tabs.Panel value="scd2">
        <Scd2Tab {...shared} table={table} />
      </Tabs.Panel>
      <Tabs.Panel value="rollups">
        <RollupsTab {...shared} table={table} tableKey={tableKey} childTables={childTables} />
      </Tabs.Panel>
      <Tabs.Panel value="scenarios">
        <ScenariosTab {...shared} tableKey={tableKey} />
      </Tabs.Panel>
    </>
  );
}
