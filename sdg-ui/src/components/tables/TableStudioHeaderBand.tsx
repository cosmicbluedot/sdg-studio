import {
  Alert,
  Badge,
  Button,
  Divider,
  FileButton,
  Group,
  NumberInput,
  SegmentedControl,
  Select,
  Stack,
  Text,
  TextInput,
} from '@mantine/core';
import { Eye, RotateCcw, Save, ShieldCheck, Upload } from 'lucide-react';
import type { ProjectConfig, TableConfig, TableDef, TableMode } from '../../types';
import { RuleExamplePopover } from '../RuleExamplePopover';
import * as tableHelpers from './datePreview';

interface TableStudioHeaderBandProps {
  table: TableDef;
  tableCfg: TableConfig;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit: boolean;
  hideInlineSaveActions: boolean;
  saving: boolean;
  previewLoading: boolean;
  activeRuleBadges: string[];
  advancedTab: string;
  parentOptions: string[];
  rowStrategy: 'fixed' | 'perParent';
  rowDriver: tableHelpers.RowCountDriverInfo | null;
  onPreview: () => void;
  onRevert: () => void;
  onSave: () => void;
  onToggleBusinessRulesTab: () => void;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onUploadSeedFile: (file: File | null) => void;
}

export function TableStudioHeaderBand({
  table,
  tableCfg,
  config,
  isDirty,
  canEdit,
  hideInlineSaveActions,
  saving,
  previewLoading,
  activeRuleBadges,
  advancedTab,
  parentOptions,
  rowStrategy,
  rowDriver,
  onPreview,
  onRevert,
  onSave,
  onToggleBusinessRulesTab,
  onUpdateTableConfig,
  onUploadSeedFile,
}: TableStudioHeaderBandProps) {
  const mode = tableCfg.mode ?? 'GENERATE';

  return (
    <Stack
      gap="sm"
      pb="md"
      style={{
        borderBottom: '1px solid var(--sdg-border)',
      }}
    >
      <Group justify="space-between" wrap="wrap" gap="xs">
        <Group gap="xs" wrap="wrap">
          {table.id.dataSource && (
            <Badge color="indigo" variant="filled">
              {table.id.dataSource}
            </Badge>
          )}
          <Text fw={700} size="lg">
            {table.id.name}
          </Text>
          {table.id.schema && (
            <Text size="sm" c="dimmed">
              ({table.id.schema})
            </Text>
          )}
          <Badge variant="outline" color="gray">
            {table.columns.length} cols
          </Badge>
          {isDirty && (
            <Badge color="orange" variant="light">
              Unsaved changes
            </Badge>
          )}
        </Group>

        <Group gap="xs" wrap="wrap">
          <Button
            size="xs"
            variant="light"
            leftSection={<Eye size={14} aria-hidden="true" />}
            loading={previewLoading}
            onClick={onPreview}
          >
            Preview Sample Rows
          </Button>
          {canEdit && !hideInlineSaveActions && (
            <>
              <Button
                size="xs"
                variant="default"
                leftSection={<RotateCcw size={14} aria-hidden="true" />}
                disabled={!isDirty}
                onClick={onRevert}
              >
                Revert
              </Button>
              <Button
                size="xs"
                leftSection={<Save size={14} aria-hidden="true" />}
                loading={saving}
                disabled={!isDirty}
                onClick={onSave}
              >
                Save Table Rules
              </Button>
            </>
          )}
        </Group>
      </Group>

      {/* Active Business Rules & Lifecycles summary strip */}
      {activeRuleBadges.length > 0 && (
        <Group
          justify="space-between"
          px="sm"
          py={6}
          style={{
            borderRadius: 8,
            background: 'var(--mantine-color-indigo-light)',
            border: '1px solid var(--mantine-color-indigo-light-hover)',
          }}
        >
          <Group gap="xs" wrap="wrap">
            <Group gap={5}>
              <ShieldCheck size={14} color="var(--mantine-color-indigo-6)" aria-hidden="true" />
              <Text size="xs" fw={700} c="indigo">
                Active Business Rules:
              </Text>
            </Group>
            {activeRuleBadges.map((label) => (
              <Badge key={label} size="xs" color="gray" variant="default">
                {label}
              </Badge>
            ))}
          </Group>
          <Button size="compact-xs" variant="default" color="indigo" onClick={onToggleBusinessRulesTab}>
            {advancedTab === 'invariants' ? 'View Columns' : 'Open Business Rules Tab'}
          </Button>
        </Group>
      )}

      <Divider color="var(--sdg-border)" />

      {/* Row population controls — inputs individually disabled so help popovers remain interactive */}
      <Group align="flex-end" wrap="wrap" gap="md">
        <Select
          size="xs"
          label="How should SDG populate this table?"
          w={300}
          disabled={!canEdit}
          data={tableHelpers.POPULATE_OPTIONS}
          value={mode}
          onChange={(v) => onUpdateTableConfig({ mode: (v as TableMode) ?? 'GENERATE' })}
        />

        {mode === 'GENERATE' && (
          <>
            {rowDriver ? (
              <Alert variant="light" color={rowDriver.color} py={6} px="sm" style={{ flex: 1, minWidth: 260 }}>
                <Text size="xs">
                  Row count driven by <strong>{rowDriver.title}</strong> ({rowDriver.prefix}
                  {rowDriver.code1 !== undefined && (
                    <>
                      <code>{rowDriver.code1}</code>
                      {rowDriver.mid}
                    </>
                  )}
                  <code>{rowDriver.parent}</code>).
                </Text>
              </Alert>
            ) : (
              <>
                {parentOptions.length > 0 && (
                  <div>
                    <Text size="xs" fw={500} mb={4}>
                      Row count strategy
                    </Text>
                    <SegmentedControl
                      size="xs"
                      disabled={!canEdit}
                      value={rowStrategy}
                      onChange={(v) =>
                        onUpdateTableConfig(
                          tableHelpers.buildRowStrategyPatch(
                            v as 'fixed' | 'perParent',
                            tableCfg,
                            config.defaultRows,
                            parentOptions[0]
                          )
                        )
                      }
                      data={tableHelpers.ROW_STRATEGY_OPTIONS}
                    />
                  </div>
                )}

                {rowStrategy === 'fixed' ? (
                  <NumberInput
                    size="xs"
                    label="Rows to generate"
                    w={150}
                    min={0}
                    disabled={!canEdit}
                    value={tableCfg.rows ?? config.defaultRows}
                    onChange={(v) => onUpdateTableConfig({ rows: Number(v) || 0 })}
                  />
                ) : (
                  <Group gap={8} align="center" pb={2} wrap="wrap">
                    <Text size="xs" fw={500}>
                      Generate
                    </Text>
                    <NumberInput
                      size="xs"
                      w={66}
                      min={0}
                      disabled={!canEdit}
                      value={tableCfg.minPerParent ?? 1}
                      onChange={(v) => onUpdateTableConfig({ minPerParent: Number(v) || 0 })}
                    />
                    <Text size="xs">to</Text>
                    <NumberInput
                      size="xs"
                      w={66}
                      min={1}
                      disabled={!canEdit}
                      value={tableCfg.maxPerParent ?? 3}
                      onChange={(v) => onUpdateTableConfig({ maxPerParent: Number(v) || 1 })}
                    />
                    <Text size="xs">rows per row in</Text>
                    <Select
                      size="xs"
                      w={210}
                      disabled={!canEdit}
                      data={parentOptions}
                      value={tableCfg.parentTable ?? parentOptions[0] ?? null}
                      onChange={(v) => onUpdateTableConfig({ parentTable: v ?? undefined })}
                    />
                    <Select
                      size="xs"
                      w={150}
                      aria-label="Count curve"
                      disabled={!canEdit}
                      data={tableHelpers.CARDINALITY_DISTRIBUTION_OPTIONS}
                      value={tableCfg.cardinalityDistribution ?? 'UNIFORM'}
                      onChange={(v) => onUpdateTableConfig(tableHelpers.getCardinalityDistributionPatch(v, tableCfg))}
                    />
                    <RuleExamplePopover ruleId="count-curve" />
                    {tableCfg.cardinalityDistribution && tableCfg.cardinalityDistribution !== 'UNIFORM' && (
                      <NumberInput
                        size="xs"
                        w={84}
                        min={0.1}
                        step={0.5}
                        disabled={!canEdit}
                        aria-label="Average rows per parent"
                        placeholder="avg"
                        value={tableCfg.cardinalityMean ?? ''}
                        onChange={(v) => onUpdateTableConfig({ cardinalityMean: v === '' ? undefined : Number(v) })}
                      />
                    )}
                    {tableCfg.cardinalityDistribution === 'NEGATIVE_BINOMIAL' && (
                      <NumberInput
                        size="xs"
                        w={74}
                        min={0.1}
                        step={0.25}
                        disabled={!canEdit}
                        aria-label="Dispersion r"
                        placeholder="r=1"
                        value={tableCfg.cardinalityDispersion ?? ''}
                        onChange={(v) =>
                          onUpdateTableConfig({ cardinalityDispersion: v === '' ? undefined : Number(v) })
                        }
                      />
                    )}
                  </Group>
                )}
              </>
            )}
            {parentOptions.length > 0 && (
              <div>
                <Group gap={6} mb={4}>
                  <Text size="xs" fw={500}>
                    Parent distribution
                  </Text>
                  <RuleExamplePopover ruleId="parent-skew" />
                </Group>
                <SegmentedControl
                  size="xs"
                  disabled={!canEdit}
                  value={tableCfg.fkDistribution ?? 'UNIFORM'}
                  onChange={(v) => onUpdateTableConfig({ fkDistribution: (v as 'UNIFORM' | 'ZIPF') ?? 'UNIFORM' })}
                  data={tableHelpers.FK_DISTRIBUTION_OPTIONS}
                />
              </div>
            )}
          </>
        )}

        {mode === 'SEED_FILE' && (
          <Group gap="xs" align="flex-end">
            <TextInput
              size="xs"
              label="Project CSV file name"
              w={200}
              disabled={!canEdit}
              placeholder="categories.csv"
              value={tableCfg.seedFile ?? ''}
              onChange={(e) => onUpdateTableConfig({ seedFile: e.currentTarget.value })}
            />
            <FileButton accept=".csv,text/csv" onChange={onUploadSeedFile}>
              {(props) => (
                <Button
                  {...props}
                  size="xs"
                  variant="light"
                  disabled={!canEdit}
                  leftSection={<Upload size={13} aria-hidden="true" />}
                >
                  Upload CSV
                </Button>
              )}
            </FileButton>
          </Group>
        )}
      </Group>
    </Stack>
  );
}
