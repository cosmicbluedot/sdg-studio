import { ActionIcon, Alert, Badge, Group, Loader, Stack, Text, Tooltip } from '@mantine/core';
import { AlertTriangle, ArrowRight, RefreshCw, Sparkles } from 'lucide-react';
import type { MicroPreviewResult, PreviewResponse } from '../../types';
import { withStableKeys } from '../../utils/listKeys';

export interface ColumnMicroDiffStripProps {
  colName: string;
  microPreview?: MicroPreviewResult | null;
  preview?: PreviewResponse | null;
  loading?: boolean;
  error?: string | null;
  onRefresh: () => void;
}

function formatDiffVal(val: unknown): string {
  if (val === null || val === undefined) return 'NULL';
  if (typeof val === 'object') return JSON.stringify(val);
  return String(val);
}

export function ColumnMicroDiffStrip({
  colName,
  microPreview,
  preview,
  loading = false,
  error = null,
  onRefresh,
}: ColumnMicroDiffStripProps) {
  const colUpper = colName.toUpperCase();
  const rowCount = microPreview
    ? Math.min(5, Math.max(microPreview.afterRows.length, microPreview.beforeRows.length))
    : 0;
  const fallbackRows = !microPreview && preview ? preview.rows.slice(0, 5) : [];
  const columnViolations = (microPreview?.violations ?? []).filter(
    (v) => !v.column || v.column.toUpperCase() === colUpper
  );
  const colMarkedChanged = Boolean(microPreview?.changedColumns?.some((c) => c.toUpperCase() === colUpper));

  return (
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
          <Sparkles size={13} color="var(--mantine-color-indigo-6)" aria-hidden="true" />
          <Text size="11px" fw={600} tt="uppercase" c="dimmed" style={{ letterSpacing: '0.03em' }}>
            Before → After
          </Text>
          {microPreview && (
            <Badge
              size="xs"
              variant="light"
              color={microPreview.durationMs <= 50 ? 'teal' : 'gray'}
              className="sdg-num"
            >
              {microPreview.durationMs} ms
            </Badge>
          )}
          {loading && <Loader size={11} />}
        </Group>
        <Tooltip label="Regenerate sample preview" withArrow>
          <ActionIcon size="sm" variant="subtle" color="gray" aria-label="Refresh sample values" onClick={onRefresh}>
            <RefreshCw size={12} aria-hidden="true" />
          </ActionIcon>
        </Tooltip>
      </Group>

      {error && (
        <Text size="11px" c="red">
          {error}
        </Text>
      )}

      {microPreview ? (
        rowCount === 0 ? (
          <Text size="11px" c="dimmed">
            No sample rows synthesized yet.
          </Text>
        ) : (
          <Stack gap={4}>
            {Array.from({ length: rowCount }, (_, i) => i).map((rowIdx) => {
              const hasBefore = rowIdx < microPreview.beforeRows.length;
              const beforeVal = hasBefore ? microPreview.beforeRows[rowIdx]?.[colName] : undefined;
              const afterVal =
                rowIdx < microPreview.afterRows.length ? microPreview.afterRows[rowIdx]?.[colName] : undefined;
              const beforeStr = formatDiffVal(beforeVal);
              const afterStr = formatDiffVal(afterVal);
              const changed = hasBefore && (beforeStr !== afterStr || colMarkedChanged);
              return (
                <Group
                  key={`diff-row-${rowIdx + 1}`}
                  gap={6}
                  wrap="nowrap"
                  px={6}
                  py={3}
                  style={{
                    borderRadius: 6,
                    background: changed
                      ? 'color-mix(in oklab, var(--mantine-color-indigo-6) 10%, transparent)'
                      : undefined,
                    border: changed
                      ? '1px solid color-mix(in oklab, var(--mantine-color-indigo-6) 28%, transparent)'
                      : '1px solid transparent',
                  }}
                >
                  <Text size="10px" c="dimmed" ff="monospace" w={16} className="sdg-num">
                    #{rowIdx + 1}
                  </Text>
                  {hasBefore && (
                    <>
                      <Text
                        size="xs"
                        ff="monospace"
                        c="dimmed"
                        td={changed ? 'line-through' : undefined}
                        truncate
                        maw={120}
                        title={beforeStr}
                      >
                        {beforeStr}
                      </Text>
                      <ArrowRight size={11} color="var(--sdg-muted)" style={{ flexShrink: 0 }} aria-hidden="true" />
                    </>
                  )}
                  <Text
                    size="xs"
                    ff="monospace"
                    fw={changed ? 700 : 500}
                    c={changed ? 'indigo' : afterVal == null ? 'dimmed' : undefined}
                    fs={afterVal == null ? 'italic' : undefined}
                    truncate
                    maw={160}
                    title={afterStr}
                  >
                    {afterStr}
                  </Text>
                </Group>
              );
            })}
          </Stack>
        )
      ) : fallbackRows.length > 0 ? (
        <Group gap={6} wrap="wrap">
          {withStableKeys(fallbackRows, (r) => String(r[colName] ?? 'NULL')).map(({ item: r, key }) => {
            const val = r[colName];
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
          })}
        </Group>
      ) : !loading && !error ? (
        <Text size="11px" c="dimmed">
          Generating live preview...
        </Text>
      ) : null}

      {columnViolations.length > 0 && (
        <Alert color="red" variant="light" py={5} px="xs" icon={<AlertTriangle size={13} aria-hidden="true" />}>
          <Stack gap={2}>
            {withStableKeys(columnViolations.slice(0, 3), (v) => `${v.ruleId}-${v.rowIndex}-${v.message}`).map(
              ({ item: v, key }) => (
                <Text key={key} size="11px">
                  Row #{v.rowIndex + 1} ({v.ruleKind}): {v.message}
                </Text>
              )
            )}
          </Stack>
        </Alert>
      )}
    </Stack>
  );
}
