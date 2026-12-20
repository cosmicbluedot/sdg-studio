import { useState } from 'react';
import {
  ActionIcon,
  Badge,
  Button,
  Card,
  Divider,
  Drawer,
  Group,
  Loader,
  Select,
  Slider,
  Stack,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { Plus, RefreshCw, SlidersHorizontal, Sparkles, Trash2, X } from 'lucide-react';
import {
  formatSqlTableName,
  type ColumnDef,
  type ColumnRuleConfig,
  type GeneratorType,
  type PreviewResponse,
  type TableConfig,
  type TableDef,
  type ValidationIssue,
  type ValidationQuickFix,
} from '../../types';
import { formatSqlType } from '../../utils/sqlTypeFormat';
import { withStableKeys } from '../../utils/listKeys';
import { ValidationIssuesBanner } from '../ValidationIssuesBanner';
import { formatSpelToPlainEnglish, VisualConditionBuilder } from '../VisualConditionBuilder';
import { ColumnGeneratorControls, defaultWeightedMixVariants } from './ColumnGeneratorControls';
import { GENERATOR_OPTIONS } from './datePreview';

export interface ColumnInspectorPanelProps {
  editingCol: ColumnDef | null;
  editingRule: ColumnRuleConfig;
  isWideStudio: boolean;
  isColumnsTab: boolean;
  table: TableDef;
  tableKey: string;
  tableCfg: TableConfig;
  canEdit: boolean;
  templateNames: string[];
  preview: PreviewResponse | null;
  previewLoading: boolean;
  validationIssues: ValidationIssue[];
  onApplyFix?: (fix: ValidationQuickFix) => Promise<void>;
  onRefreshPreview: () => void;
  onUpdateColumnRule: (colName: string, patch: Partial<ColumnRuleConfig>) => void;
  onResetColumnRule: (colName: string) => void;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddColumnCheck: (name: string, expression: string) => void;
  onClose: () => void;
}

export function ColumnInspectorPanel({
  editingCol,
  editingRule,
  isWideStudio,
  isColumnsTab,
  table,
  tableKey,
  tableCfg,
  canEdit,
  templateNames,
  preview,
  previewLoading,
  validationIssues,
  onApplyFix,
  onRefreshPreview,
  onUpdateColumnRule,
  onResetColumnRule,
  onUpdateTableConfig,
  onAddColumnCheck,
  onClose,
}: ColumnInspectorPanelProps) {
  const [colCheckExpr, setColCheckExpr] = useState('');
  const [colCheckName, setColCheckName] = useState('');

  function handleClose() {
    onClose();
    setColCheckExpr('');
    setColCheckName('');
  }

  function renderInspectorBody(col: ColumnDef, rule: ColumnRuleConfig, inDrawer: boolean) {
    const colLower = col.name.toLowerCase();
    const matchingRowChecks = (tableCfg.rowInvariants ?? [])
      .map((ri, idx) => ({ ri, idx }))
      .filter(({ ri }) => ri.expression?.toLowerCase().includes(colLower));
    const linkedBadges: { label: string; color: string }[] = [];
    if ((tableCfg.siblingSplits ?? []).some((s) => s.column.toLowerCase() === colLower)) {
      linkedBadges.push({ label: 'Exact Total Split', color: 'gray' });
    }
    if (
      (tableCfg.nonOverlappingRanges ?? []).some(
        (n) => n.startColumn.toLowerCase() === colLower || n.endColumn.toLowerCase() === colLower
      )
    ) {
      linkedBadges.push({ label: 'No Double-Booking', color: 'orange' });
    }
    if ((tableCfg.exclusiveGroups ?? []).some((g) => g.columns.some((c) => c.toLowerCase() === colLower))) {
      linkedBadges.push({ label: 'Either / Or', color: 'orange' });
    }
    if ((tableCfg.logicalUniqueKeys ?? []).some((u) => u.columns.some((c) => c.toLowerCase() === colLower))) {
      linkedBadges.push({ label: 'No Duplicates', color: 'gray' });
    }
    if ((tableCfg.linkedColumns ?? []).some((l) => l.columns.some((c) => c.toLowerCase() === colLower))) {
      linkedBadges.push({ label: 'Linked Stats', color: 'indigo' });
    }
    if ((tableCfg.nullGroups ?? []).some((g) => g.columns.some((c) => c.toLowerCase() === colLower))) {
      linkedBadges.push({ label: 'Blank Together', color: 'gray' });
    }
    if ((tableCfg.timeSeriesDrifts ?? []).some((d) => d.column.toLowerCase() === colLower)) {
      linkedBadges.push({ label: 'Time-Series Drift', color: 'gray' });
    }
    if ((tableCfg.categoricalDependencies ?? []).some((d) => d.targetColumn.toLowerCase() === colLower)) {
      linkedBadges.push({ label: 'Conditional Category', color: 'gray' });
    }
    const generatedCols = table.columns.filter((c) => !c.systemManaged).map((c) => c.name);
    const hasDbManagedCols = table.columns.some((c) => c.systemManaged);

    return (
      <Stack gap="md">
        {/* Live Column Sample Values strip — updates automatically as rules change */}
        <Stack
          gap={6}
          p="xs"
          style={{
            background: 'var(--sdg-surface-subtle)',
            border: '1px solid var(--sdg-border)',
            borderRadius: 8,
          }}
        >
          <Group justify="space-between" gap="xs">
            <Group gap={6}>
              <Sparkles size={13} color="var(--mantine-color-indigo-6)" />
              <Text size="11px" fw={600} tt="uppercase" c="dimmed" style={{ letterSpacing: '0.03em' }}>
                Live Sample Values
              </Text>
              {previewLoading && <Loader size={11} />}
            </Group>
            <Tooltip label="Regenerate sample preview" withArrow>
              <ActionIcon
                size="xs"
                variant="subtle"
                color="gray"
                aria-label="Refresh sample values"
                onClick={onRefreshPreview}
              >
                <RefreshCw size={12} />
              </ActionIcon>
            </Tooltip>
          </Group>
          <Group gap={6} wrap="wrap">
            {withStableKeys((preview?.rows ?? []).slice(0, 5), (r) => String(r[col.name] ?? 'NULL')).map(
              ({ item: r, key }) => {
                const val = r[col.name];
                return (
                  <Badge
                    key={key}
                    size="xs"
                    variant="default"
                    color="gray"
                    ff="monospace"
                    maw={180}
                    style={{ fontWeight: 500, textTransform: 'none' }}
                  >
                    {val == null ? 'NULL' : String(val)}
                  </Badge>
                );
              }
            )}
            {!preview && !previewLoading && (
              <Text size="11px" c="dimmed">
                Generating live preview...
              </Text>
            )}
          </Group>
        </Stack>

        <ValidationIssuesBanner
          compact
          canEdit={canEdit}
          onApplyFix={onApplyFix}
          issues={validationIssues.filter(
            (i) =>
              i.column != null &&
              i.column.toLowerCase() === colLower &&
              (i.table == null ||
                i.table.toLowerCase() === tableKey.toLowerCase() ||
                i.table.toLowerCase() === formatSqlTableName(table.id).toLowerCase())
          )}
        />

        {templateNames.length > 0 && (
          <Select
            size={inDrawer ? 'sm' : 'xs'}
            label="Reusable Rule Template (optional)"
            clearable
            placeholder="None (configure directly below)"
            data={templateNames}
            value={rule.template ?? null}
            onChange={(v) => onUpdateColumnRule(col.name, { template: v ?? undefined })}
          />
        )}

        <Select
          size={inDrawer ? 'sm' : 'xs'}
          label="Value Generator"
          data={GENERATOR_OPTIONS}
          value={rule.type ?? 'AUTO'}
          onChange={(v) => {
            const nextType = (v as GeneratorType) ?? 'AUTO';
            if (nextType === 'WEIGHTED_MIX' && (!rule.variants || rule.variants.length === 0)) {
              onUpdateColumnRule(col.name, {
                type: nextType,
                variants: defaultWeightedMixVariants(col),
              });
            } else {
              onUpdateColumnRule(col.name, { type: nextType });
            }
          }}
        />

        <Divider label="Generator Settings" labelPosition="left" />
        <ColumnGeneratorControls
          col={col}
          rule={rule}
          table={table}
          onPatch={(patch) => onUpdateColumnRule(col.name, patch)}
        />

        {col.nullable && (
          <>
            <Divider label="Null Rate" labelPosition="left" />
            <Stack gap={4}>
              <Group justify="space-between">
                <Text size="xs" c="dimmed">
                  Percentage of generated rows set to NULL
                </Text>
                <Badge size="sm" variant="light">
                  {Math.round((rule.nullRate ?? 0) * 100)}%
                </Badge>
              </Group>
              <Slider
                min={0}
                max={95}
                step={5}
                value={Math.round((rule.nullRate ?? 0) * 100)}
                onChange={(v) => onUpdateColumnRule(col.name, { nullRate: v / 100 })}
              />
            </Stack>
          </>
        )}

        {/* Non-conflicting Column Checks & Linked Business Rules (synced with Business Rules & Quality Report) */}
        <Divider label={`Extra Checks & Business Rules on ${col.name}`} labelPosition="left" />
        <Stack gap="xs">
          {linkedBadges.length > 0 && (
            <Group gap={6} wrap="wrap">
              <Text size="xs" c="dimmed">
                Also governed by:
              </Text>
              {withStableKeys(linkedBadges, (b) => `${b.color}:${b.label}`).map(({ item: b, key }) => (
                <Badge key={key} size="xs" color={b.color} variant="light">
                  {b.label}
                </Badge>
              ))}
            </Group>
          )}

          {matchingRowChecks.map(({ ri, idx }) => (
            <Group
              key={idx}
              justify="space-between"
              px="xs"
              py={6}
              style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
            >
              <div>
                <Text size="xs" fw={600}>
                  {ri.name || `Check #${idx + 1}`}
                </Text>
                <Text size="11px" c="dimmed" ff="monospace">
                  {formatSpelToPlainEnglish(ri.expression)}
                </Text>
              </div>
              {canEdit && (
                <ActionIcon
                  className="sdg-danger-hover"
                  size="xs"
                  variant="subtle"
                  color="gray"
                  aria-label="Remove check"
                  onClick={() =>
                    onUpdateTableConfig({
                      rowInvariants: (tableCfg.rowInvariants ?? []).filter((_, i) => i !== idx),
                    })
                  }
                >
                  <Trash2 size={12} />
                </ActionIcon>
              )}
            </Group>
          ))}

          {canEdit && (
            <Card withBorder p="xs" radius="sm">
              <Stack gap="xs">
                <Text size="xs" fw={600} c="dimmed">
                  + Add Check on {col.name} (synced with Business Rules &amp; Quality Report)
                </Text>
                <TextInput
                  size="xs"
                  label="Check Name (optional)"
                  placeholder={`e.g. ${col.name} valid range`}
                  value={colCheckName}
                  onChange={(e) => setColCheckName(e.currentTarget.value)}
                />
                <VisualConditionBuilder
                  variable="row"
                  columns={generatedCols}
                  compareColumns={generatedCols}
                  lockedColumn={col.name}
                  value={colCheckExpr}
                  onChange={setColCheckExpr}
                  label={`${col.name} must be...`}
                  placeholderValue="e.g. 0 or 20200101"
                />
                {hasDbManagedCols && (
                  <Text size="11px" c="dimmed">
                    Tip: DB-managed columns (like <code>SYS_START</code>) are populated by the database at insert time,
                    so use <code>End Date = TODAY-1d</code> instead of comparing against them here.
                  </Text>
                )}
                <Group justify="flex-end">
                  <Button
                    size="xs"
                    variant="light"
                    color="gray"
                    leftSection={<Plus size={12} />}
                    disabled={!colCheckExpr.trim()}
                    onClick={() => {
                      const name = colCheckName.trim() || `${col.name} check`;
                      const expr = colCheckExpr.trim();
                      onAddColumnCheck(name, expr);
                      setColCheckName('');
                      setColCheckExpr('');
                    }}
                  >
                    Add Check
                  </Button>
                </Group>
              </Stack>
            </Card>
          )}
        </Stack>
      </Stack>
    );
  }

  function renderInspectorFooter(col: ColumnDef, inDrawer: boolean) {
    return (
      <Group justify="space-between">
        <Button
          size="xs"
          variant="subtle"
          color="gray"
          onClick={() => {
            onResetColumnRule(col.name);
            if (inDrawer) onClose();
          }}
        >
          Reset to Auto
        </Button>
        <Button size="xs" onClick={onClose}>
          Done
        </Button>
      </Group>
    );
  }

  return (
    <>
      {/* Viewport-Docked Non-Modal Column Inspector (desktop >= 1180px — full viewport height, single internal scroll, pinned footer!) */}
      {editingCol && isWideStudio && isColumnsTab && (
        <aside className="sdg-studio-inspector" aria-label={`Column inspector for ${editingCol.name}`}>
          <Group justify="space-between" px="md" py="sm" className="sdg-studio-inspector-header">
            <Group gap="xs" wrap="nowrap" style={{ minWidth: 0 }}>
              <SlidersHorizontal size={15} color="var(--mantine-color-indigo-6)" style={{ flexShrink: 0 }} />
              <Text fw={700} size="sm" truncate>
                {editingCol.name}
              </Text>
              <Badge size="xs" variant="light" color="gray" ff="monospace" style={{ flexShrink: 0 }}>
                {formatSqlType(editingCol)}
              </Badge>
            </Group>
            <ActionIcon size="sm" variant="subtle" color="gray" aria-label="Close inspector" onClick={handleClose}>
              <X size={15} />
            </ActionIcon>
          </Group>
          <div className="sdg-studio-inspector-body">{renderInspectorBody(editingCol, editingRule, false)}</div>
          <div className="sdg-studio-inspector-footer">{renderInspectorFooter(editingCol, false)}</div>
        </aside>
      )}

      {/* Slide-Out Column Rule Editor Drawer (mounted ONLY on narrower viewports < 1180px or outside Columns tab) */}
      {(!isWideStudio || !isColumnsTab) && (
        <Drawer
          opened={editingCol != null}
          onClose={handleClose}
          position="right"
          size="lg"
          styles={{
            content: { display: 'flex', flexDirection: 'column' },
            body: { flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', padding: 0 },
          }}
          title={
            editingCol ? (
              <Group gap="xs">
                <SlidersHorizontal size={16} />
                <Text fw={700} size="md">
                  {editingCol.name}
                </Text>
                <Badge size="xs" variant="light" color="gray" ff="monospace">
                  {formatSqlType(editingCol)}
                </Badge>
              </Group>
            ) : null
          }
        >
          {editingCol && (
            <>
              <div className="sdg-studio-inspector-body">{renderInspectorBody(editingCol, editingRule, true)}</div>
              <div className="sdg-studio-inspector-footer">{renderInspectorFooter(editingCol, true)}</div>
            </>
          )}
        </Drawer>
      )}
    </>
  );
}
