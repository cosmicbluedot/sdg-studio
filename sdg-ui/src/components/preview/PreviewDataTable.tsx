import { Badge, Button, Group, Stack, Table, Text, Tooltip } from '@mantine/core';
import { Check, Copy } from 'lucide-react';
import { type KeyboardEvent, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useVirtualRows } from '../../hooks/useVirtualRows';
import type { ColumnRuleHighlight, PreviewViolation } from '../../types';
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
  violations?: readonly PreviewViolation[];
  highlightedRows?: ReadonlySet<number>;
  onViolationClick?: (violation: PreviewViolation) => void;
  emptyMessage?: string;
  maxHeight?: number | string;
  showCopyActions?: boolean;
  maxCellLength?: number;
}

const ROW_HEIGHT_PX = 32;
const VIRTUAL_THRESHOLD = 50;

function formatGeneratorBadge(highlight?: ColumnRuleHighlight): string | null {
  if (!highlight?.generatorType) return null;
  const g = highlight.generatorType.trim().toUpperCase();
  if (!g || g === 'AUTO' || g === 'DEFAULT') return null;
  return g;
}

async function copyTextToClipboard(text: string): Promise<void> {
  if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
    await navigator.clipboard.writeText(text);
  }
}

export function PreviewDataTable({
  ariaLabel,
  columns,
  rows,
  highlights,
  violations,
  highlightedRows,
  onViolationClick,
  emptyMessage = 'No preview rows generated.',
  maxHeight = 240,
  showCopyActions = false,
  maxCellLength = 44,
}: PreviewDataTableProps) {
  const [copiedKind, setCopiedKind] = useState<'json' | 'csv' | null>(null);
  const copyTimerRef = useRef<number | null>(null);
  const [activeCell, setActiveCell] = useState<{ row: number; col: number }>({ row: 0, col: 0 });
  const pendingFocusRef = useRef<{ row: number; col: number } | null>(null);
  const tbodyRef = useRef<HTMLTableSectionElement | null>(null);

  const numericMaxHeight = typeof maxHeight === 'number' ? maxHeight : 360;
  const { containerRef, virtualItems, topSpacerHeight, bottomSpacerHeight, isVirtualized, onScroll, scrollToIndex } =
    useVirtualRows<Record<string, unknown>, HTMLElement>({
      items: rows,
      itemHeight: ROW_HEIGHT_PX,
      containerHeight: numericMaxHeight,
      overscan: 6,
      threshold: VIRTUAL_THRESHOLD,
    });

  useEffect(() => {
    return () => {
      if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current);
    };
  }, []);

  useEffect(() => {
    setActiveCell((prev) => {
      const nextRow = rows.length === 0 ? 0 : Math.min(prev.row, rows.length - 1);
      const nextCol = columns.length === 0 ? 0 : Math.min(prev.col, columns.length - 1);
      return prev.row === nextRow && prev.col === nextCol ? prev : { row: nextRow, col: nextCol };
    });
  }, [rows.length, columns.length]);

  useEffect(() => {
    const target = pendingFocusRef.current;
    if (!target) return;
    const cell = tbodyRef.current?.querySelector<HTMLElement>(
      `[data-cell-row="${target.row}"][data-cell-col="${target.col}"]`
    );
    if (cell) {
      pendingFocusRef.current = null;
      cell.focus();
    }
  });

  const highlightMap = useMemo(() => {
    const map = new Map<string, ColumnRuleHighlight>();
    for (const h of highlights ?? []) {
      map.set(h.column.toUpperCase(), h);
    }
    return map;
  }, [highlights]);

  const { cellViolationMap, rowViolationMap } = useMemo(() => {
    const cellMap = new Map<string, PreviewViolation>();
    const rowMap = new Map<number, PreviewViolation>();
    for (const v of violations ?? []) {
      if (v.column) {
        const key = `${v.rowIndex}::${v.column.toUpperCase()}`;
        if (!cellMap.has(key)) cellMap.set(key, v);
      } else if (!rowMap.has(v.rowIndex)) {
        rowMap.set(v.rowIndex, v);
      }
    }
    return { cellViolationMap: cellMap, rowViolationMap: rowMap };
  }, [violations]);

  const handleCopyAction = useCallback(
    (kind: 'json' | 'csv') => {
      const payload = kind === 'json' ? serializeRowsToJson(rows) : serializeRowsToCsv(columns, rows);
      void copyTextToClipboard(payload);
      setCopiedKind(kind);
      if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current);
      copyTimerRef.current = window.setTimeout(() => setCopiedKind(null), 1500);
    },
    [columns, rows]
  );

  const handleCellKeyDown = useCallback(
    (e: KeyboardEvent<HTMLTableCellElement>, rowIdx: number, colIdx: number) => {
      if (rows.length === 0 || columns.length === 0) return;

      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'c') {
        const selected = typeof window !== 'undefined' ? window.getSelection()?.toString() : '';
        if (!selected) {
          e.preventDefault();
          const val = formatCellValue(rows[rowIdx]?.[columns[colIdx]]);
          void copyTextToClipboard(val);
        }
        return;
      }

      if (e.key === 'Enter' && onViolationClick) {
        const colName = columns[colIdx];
        const cellViolation =
          cellViolationMap.get(`${rowIdx}::${colName.toUpperCase()}`) ?? rowViolationMap.get(rowIdx);
        if (cellViolation) {
          e.preventDefault();
          onViolationClick(cellViolation);
          return;
        }
      }

      let nextRow = rowIdx;
      let nextCol = colIdx;
      if (e.key === 'ArrowUp') nextRow = Math.max(0, rowIdx - 1);
      else if (e.key === 'ArrowDown') nextRow = Math.min(rows.length - 1, rowIdx + 1);
      else if (e.key === 'ArrowLeft') nextCol = Math.max(0, colIdx - 1);
      else if (e.key === 'ArrowRight') nextCol = Math.min(columns.length - 1, colIdx + 1);
      else if (e.key === 'Home') {
        nextCol = 0;
        if (e.ctrlKey || e.metaKey) nextRow = 0;
      } else if (e.key === 'End') {
        nextCol = columns.length - 1;
        if (e.ctrlKey || e.metaKey) nextRow = rows.length - 1;
      } else {
        return;
      }

      e.preventDefault();
      if (nextRow !== rowIdx || nextCol !== colIdx) {
        pendingFocusRef.current = { row: nextRow, col: nextCol };
        setActiveCell({ row: nextRow, col: nextCol });
        if (isVirtualized && nextRow !== rowIdx) {
          scrollToIndex(nextRow);
        }
      }
    },
    [rows, columns, isVirtualized, scrollToIndex, onViolationClick, cellViolationMap, rowViolationMap]
  );

  const colSpan = Math.max(1, columns.length);

  return (
    <Stack gap="xs">
      {showCopyActions && (
        <Group justify="flex-end" gap={6} wrap="nowrap">
          <Button
            size="compact-xs"
            variant="default"
            leftSection={
              copiedKind === 'json' ? <Check size={12} aria-hidden="true" /> : <Copy size={12} aria-hidden="true" />
            }
            onClick={() => handleCopyAction('json')}
          >
            {copiedKind === 'json' ? 'Copied JSON' : 'Copy JSON'}
          </Button>
          <Button
            size="compact-xs"
            variant="default"
            leftSection={
              copiedKind === 'csv' ? <Check size={12} aria-hidden="true" /> : <Copy size={12} aria-hidden="true" />
            }
            onClick={() => handleCopyAction('csv')}
          >
            {copiedKind === 'csv' ? 'Copied CSV' : 'Copy CSV'}
          </Button>
        </Group>
      )}

      <section
        ref={containerRef}
        onScroll={onScroll}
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
          aria-rowcount={rows.length + 1}
          aria-colcount={columns.length}
          style={{ whiteSpace: 'nowrap', borderCollapse: 'separate', borderSpacing: 0 }}
        >
          <Table.Thead style={{ position: 'sticky', top: 0, zIndex: 1, background: 'var(--sdg-surface-bg)' }}>
            <Table.Tr aria-rowindex={1}>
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
          <Table.Tbody ref={tbodyRef}>
            {rows.length === 0 ? (
              <Table.Tr>
                <Table.Td colSpan={colSpan} ta="center" c="dimmed">
                  {emptyMessage}
                </Table.Td>
              </Table.Tr>
            ) : (
              <>
                {isVirtualized && topSpacerHeight > 0 && (
                  <Table.Tr aria-hidden="true" role="presentation">
                    <Table.Td
                      colSpan={colSpan}
                      style={{ height: topSpacerHeight, padding: 0, border: 0, lineHeight: 0 }}
                    />
                  </Table.Tr>
                )}
                {virtualItems.map(({ item: row, index: rowIndex }) => {
                  const rowViolation = rowViolationMap.get(rowIndex);
                  const isRowSpotlight = Boolean(highlightedRows?.has(rowIndex) || rowViolation);
                  return (
                    <Table.Tr
                      key={`row-${rowIndex}`}
                      aria-rowindex={rowIndex + 2}
                      data-row-highlighted={isRowSpotlight ? 'true' : undefined}
                      style={
                        rowViolation
                          ? { background: 'rgba(250, 82, 82, 0.08)' }
                          : isRowSpotlight
                            ? { background: 'rgba(92, 124, 250, 0.12)' }
                            : undefined
                      }
                    >
                      {columns.map((col, colIndex) => {
                        const rawVal = row[col];
                        const cellViolation = cellViolationMap.get(`${rowIndex}::${col.toUpperCase()}`);
                        const isActive = activeCell.row === rowIndex && activeCell.col === colIndex;
                        const cellStyle = cellViolation
                          ? {
                              background: 'rgba(250, 82, 82, 0.16)',
                              boxShadow: 'inset 0 0 0 1px var(--mantine-color-red-5)',
                              cursor: onViolationClick ? 'pointer' : undefined,
                            }
                          : undefined;

                        const content =
                          rawVal === null || rawVal === undefined ? (
                            <Text span c="dimmed" fs="italic" fz="xs">
                              NULL
                            </Text>
                          ) : (
                            (() => {
                              const str = formatCellValue(rawVal);
                              const { display, truncated } = truncateCellText(str, maxCellLength);
                              return truncated ? (
                                <Tooltip
                                  label={str}
                                  multiline
                                  maw={340}
                                  events={{ hover: true, focus: true, touch: true }}
                                >
                                  <span>{display}</span>
                                </Tooltip>
                              ) : (
                                display
                              );
                            })()
                          );

                        return (
                          <Table.Td
                            key={col}
                            ff="monospace"
                            className={rawVal == null ? undefined : 'sdg-num'}
                            tabIndex={isActive ? 0 : -1}
                            data-cell-row={rowIndex}
                            data-cell-col={colIndex}
                            aria-invalid={cellViolation ? 'true' : undefined}
                            style={cellStyle}
                            onFocus={() => {
                              if (activeCell.row !== rowIndex || activeCell.col !== colIndex) {
                                setActiveCell({ row: rowIndex, col: colIndex });
                              }
                            }}
                            onKeyDown={(e) => handleCellKeyDown(e, rowIndex, colIndex)}
                            onClick={
                              cellViolation && onViolationClick ? () => onViolationClick(cellViolation) : undefined
                            }
                          >
                            {cellViolation ? (
                              <Tooltip
                                label={`${cellViolation.ruleKind}: ${cellViolation.message}`}
                                multiline
                                maw={320}
                                events={{ hover: true, focus: true, touch: true }}
                              >
                                <span>{content}</span>
                              </Tooltip>
                            ) : (
                              content
                            )}
                          </Table.Td>
                        );
                      })}
                    </Table.Tr>
                  );
                })}
                {isVirtualized && bottomSpacerHeight > 0 && (
                  <Table.Tr aria-hidden="true" role="presentation">
                    <Table.Td
                      colSpan={colSpan}
                      style={{ height: bottomSpacerHeight, padding: 0, border: 0, lineHeight: 0 }}
                    />
                  </Table.Tr>
                )}
              </>
            )}
          </Table.Tbody>
        </Table>
      </section>
    </Stack>
  );
}
