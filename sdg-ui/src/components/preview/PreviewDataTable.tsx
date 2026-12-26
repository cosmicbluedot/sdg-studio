import { Badge, Button, CopyButton, Group, Stack, Table, Text, Tooltip } from '@mantine/core';
import { Check, Copy } from 'lucide-react';
import { useMemo } from 'react';
import type { ColumnRuleHighlight } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import {
  formatCellValue,
  serializeRowsToCsv,
  serializeRowsToJson,
  truncateCellText,
} from '../../utils/previewTableHelpers';

export interface PreviewDataTableProps {
  ariaLabel: string;
  columns: readonly string[];
  rows: readonly Record<string, unknown>[];
  highlights?: readonly ColumnRuleHighlight[];
  emptyMessage?: string;
  maxHeight?: number | string;
  showCopyActions?: boolean;
  maxCellLength?: number;
}

function formatGeneratorBadge(highlight?: ColumnRuleHighlight): string | null {
  if (!highlight?.generatorType) return null;
  const g = highlight.generatorType.trim().toUpperCase();
  if (!g || g === 'AUTO' || g === 'DEFAULT') return null;
  return g;
}

export function PreviewDataTable({
  ariaLabel,
  columns,
  rows,
  highlights,
  emptyMessage = 'No preview rows generated.',
  maxHeight = 240,
  showCopyActions = false,
  maxCellLength = 44,
}: PreviewDataTableProps) {
  const highlightMap = useMemo(() => {
    const map = new Map<string, ColumnRuleHighlight>();
    for (const h of highlights ?? []) {
      map.set(h.column.toUpperCase(), h);
    }
    return map;
  }, [highlights]);

  const jsonPayload = useMemo(() => (showCopyActions ? serializeRowsToJson(rows) : ''), [showCopyActions, rows]);
  const csvPayload = useMemo(
    () => (showCopyActions ? serializeRowsToCsv(columns, rows) : ''),
    [showCopyActions, columns, rows]
  );

  return (
    <Stack gap="xs">
      {showCopyActions && (
        <Group justify="flex-end" gap={6} wrap="nowrap">
          <CopyButton value={jsonPayload}>
            {({ copied, copy }) => (
              <Button
                size="compact-xs"
                variant="default"
                leftSection={copied ? <Check size={12} aria-hidden="true" /> : <Copy size={12} aria-hidden="true" />}
                onClick={copy}
              >
                {copied ? 'Copied JSON' : 'Copy JSON'}
              </Button>
            )}
          </CopyButton>
          <CopyButton value={csvPayload}>
            {({ copied, copy }) => (
              <Button
                size="compact-xs"
                variant="default"
                leftSection={copied ? <Check size={12} aria-hidden="true" /> : <Copy size={12} aria-hidden="true" />}
                onClick={copy}
              >
                {copied ? 'Copied CSV' : 'Copy CSV'}
              </Button>
            )}
          </CopyButton>
        </Group>
      )}

      <section
        // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
        tabIndex={0}
        aria-label={ariaLabel}
        style={{
          overflow: 'auto',
          maxHeight,
          borderRadius: 6,
          border: '1px solid var(--sdg-border)',
        }}
      >
        <Table
          striped
          highlightOnHover
          fz="xs"
          style={{ whiteSpace: 'nowrap', borderCollapse: 'separate', borderSpacing: 0 }}
        >
          <Table.Thead style={{ position: 'sticky', top: 0, zIndex: 1, background: 'var(--sdg-surface-bg)' }}>
            <Table.Tr>
              {columns.map((col) => {
                const hl = highlightMap.get(col.toUpperCase());
                const genBadge = formatGeneratorBadge(hl);
                return (
                  <Table.Th key={col} scope="col" ff="monospace">
                    <Group gap={4} wrap="nowrap">
                      <span>{col}</span>
                      {hl?.primaryKey && (
                        <Badge size="xs" variant="light" color="indigo">
                          PK
                        </Badge>
                      )}
                      {hl?.foreignKey && (
                        <Badge size="xs" variant="light" color="violet" className="sdg-badge-fk">
                          FK
                        </Badge>
                      )}
                      {genBadge && (
                        <Badge size="xs" variant="outline" color="gray">
                          {genBadge}
                        </Badge>
                      )}
                      {hl?.hasMask && (
                        <Badge size="xs" variant="filled" color="teal">
                          MASKED
                        </Badge>
                      )}
                    </Group>
                  </Table.Th>
                );
              })}
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {rows.length === 0 ? (
              <Table.Tr>
                <Table.Td colSpan={Math.max(1, columns.length)} ta="center" c="dimmed">
                  {emptyMessage}
                </Table.Td>
              </Table.Tr>
            ) : (
              withStableKeys(rows, (row) => columns.map((c) => formatCellValue(row[c])).join('\x1f')).map(
                ({ item: row, key }) => (
                  <Table.Tr key={key}>
                    {columns.map((col) => {
                      const rawVal = row[col];
                      if (rawVal === null || rawVal === undefined) {
                        return (
                          <Table.Td key={col} ff="monospace">
                            <Text span c="dimmed" fs="italic" fz="xs">
                              NULL
                            </Text>
                          </Table.Td>
                        );
                      }
                      const str = formatCellValue(rawVal);
                      const { display, truncated } = truncateCellText(str, maxCellLength);
                      return (
                        <Table.Td key={col} ff="monospace" className="sdg-num">
                          {truncated ? (
                            <Tooltip label={str} multiline maw={340} events={{ hover: true, focus: true, touch: true }}>
                              <span>{display}</span>
                            </Tooltip>
                          ) : (
                            display
                          )}
                        </Table.Td>
                      );
                    })}
                  </Table.Tr>
                )
              )
            )}
          </Table.Tbody>
        </Table>
      </section>
    </Stack>
  );
}
