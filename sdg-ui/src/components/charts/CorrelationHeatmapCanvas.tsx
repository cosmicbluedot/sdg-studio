import { Badge, Button, Group, Paper, Select, Stack, Table, Text, useComputedColorScheme } from '@mantine/core';
import { Grid3x3, Table2 } from 'lucide-react';
import { type KeyboardEvent, type MouseEvent, useEffect, useMemo, useRef, useState } from 'react';
import type { CorrelationFidelity } from '../../types';

export interface CorrelationHeatmapCanvasProps {
  correlations: CorrelationFidelity[];
  title?: string;
}

interface MatrixCell {
  rowCol: string;
  colCol: string;
  isDiagonal: boolean;
  correlation: CorrelationFidelity | null;
}

const LABEL_LEFT_PX = 96;
const LABEL_TOP_PX = 42;
const LEGEND_HEIGHT_PX = 34;
const MIN_CELL_PX = 36;
const MAX_CELL_PX = 58;

function clampR(val: number): number {
  if (!Number.isFinite(val)) return 0;
  return Math.max(-1, Math.min(1, val));
}

function interpolateDivergingColor(r: number, dark: boolean): { bg: string; fg: string } {
  const clamped = clampR(r);
  const mag = Math.abs(clamped);
  const base = dark ? [37, 38, 43] : [248, 249, 250];
  // Colorblind-safe Okabe-Ito diverging endpoints: Blue (#0072B2) for -1, Vermilion (#D55E00) for +1
  const target = clamped < 0 ? [0, 114, 178] : [213, 94, 0];
  const mix = (a: number, b: number) => Math.round(a + (b - a) * mag);
  const red = mix(base[0], target[0]);
  const green = mix(base[1], target[1]);
  const blue = mix(base[2], target[2]);
  const luminance = (0.2126 * red + 0.7152 * green + 0.0722 * blue) / 255;
  const fg = luminance < 0.52 ? '#ffffff' : '#111827';
  return { bg: `rgb(${red}, ${green}, ${blue})`, fg };
}

function truncateLabel(text: string, maxLen = 11): string {
  return text.length > maxLen ? `${text.slice(0, maxLen - 1)}…` : text;
}

function formatCellReadout(cell: MatrixCell | null): string {
  if (!cell) return 'No cell selected';
  if (cell.isDiagonal) {
    return `${cell.rowCol} ↔ ${cell.colCol}: diagonal self-correlation r = 1.00`;
  }
  if (!cell.correlation) {
    return `${cell.rowCol} ↔ ${cell.colCol}: no linked correlation configured`;
  }
  const c = cell.correlation;
  const delta = c.observedR - c.targetR;
  const tailNote = c.tailDegreesOfFreedom != null ? `, Student-t df=${c.tailDegreesOfFreedom}` : '';
  return `${c.columnA} ↔ ${c.columnB}: observed r = ${c.observedR.toFixed(2)}, target r = ${c.targetR.toFixed(2)}, delta = ${delta >= 0 ? '+' : ''}${delta.toFixed(2)}, pairs = ${c.pairCount.toLocaleString()}, status = ${c.status}${tailNote}`;
}

export function CorrelationHeatmapCanvas({
  correlations,
  title = 'Correlation Matrix Heatmap',
}: CorrelationHeatmapCanvasProps) {
  const colorScheme = useComputedColorScheme('light', { getInitialValueInEffect: true });
  const isDark = colorScheme === 'dark';

  const byTable = useMemo(() => {
    const map = new Map<string, CorrelationFidelity[]>();
    for (const c of correlations) {
      const key = c.table || 'default';
      const list = map.get(key);
      if (list) list.push(c);
      else map.set(key, [c]);
    }
    return map;
  }, [correlations]);

  const tableNames = useMemo(() => Array.from(byTable.keys()), [byTable]);
  const [selectedTable, setSelectedTable] = useState<string>(() => tableNames[0] ?? '');
  const activeTable = tableNames.includes(selectedTable) ? selectedTable : (tableNames[0] ?? '');

  const [showAccessibleTable, setShowAccessibleTable] = useState(false);
  const [activeCoord, setActiveCoord] = useState<{ row: number; col: number }>({ row: 0, col: 1 });
  const canvasRef = useRef<HTMLCanvasElement | null>(null);

  const { columns, matrix } = useMemo(() => {
    const items = byTable.get(activeTable) ?? [];
    const colSet = new Set<string>();
    const pairMap = new Map<string, CorrelationFidelity>();
    for (const item of items) {
      colSet.add(item.columnA);
      colSet.add(item.columnB);
      pairMap.set(`${item.columnA}::${item.columnB}`, item);
      pairMap.set(`${item.columnB}::${item.columnA}`, item);
    }
    const cols = Array.from(colSet).sort((a, b) => a.localeCompare(b));
    const grid: MatrixCell[][] = cols.map((rowCol, r) =>
      cols.map((colCol, c) => ({
        rowCol,
        colCol,
        isDiagonal: r === c,
        correlation: r === c ? null : (pairMap.get(`${rowCol}::${colCol}`) ?? null),
      }))
    );
    return { columns: cols, matrix: grid };
  }, [byTable, activeTable]);

  useEffect(() => {
    setActiveCoord((prev) => {
      if (columns.length === 0) return { row: 0, col: 0 };
      const maxIdx = columns.length - 1;
      const defaultCol = columns.length > 1 ? 1 : 0;
      return {
        row: Math.min(prev.row, maxIdx),
        col: prev.row === 0 && prev.col === 0 ? defaultCol : Math.min(prev.col, maxIdx),
      };
    });
  }, [columns.length]);

  const n = columns.length;
  const cellSize = n <= 4 ? MAX_CELL_PX : n <= 7 ? 46 : MIN_CELL_PX;
  const gridPx = n * cellSize;
  const canvasW = LABEL_LEFT_PX + gridPx + 16;
  const canvasH = LABEL_TOP_PX + gridPx + LEGEND_HEIGHT_PX + 8;

  useEffect(() => {
    if (showAccessibleTable || n === 0) return;
    const canvas = canvasRef.current;
    if (!canvas) return;
    let ctx: CanvasRenderingContext2D | null = null;
    try {
      ctx = canvas.getContext('2d');
    } catch {
      return;
    }
    if (!ctx) return;

    const dpr = typeof window !== 'undefined' ? Math.max(1, Math.min(3, window.devicePixelRatio || 1)) : 1;
    canvas.width = canvasW * dpr;
    canvas.height = canvasH * dpr;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, canvasW, canvasH);

    const textColor = isDark ? '#e9ecef' : '#1f2937';
    const mutedText = isDark ? '#adb5bd' : '#4b5563';
    const gridBorder = isDark ? '#373a40' : '#dee2e6';
    const emptyBg = isDark ? '#2c2e33' : '#f1f3f5';

    ctx.font = '600 11px ui-monospace, SFMono-Regular, Menlo, monospace';
    ctx.textBaseline = 'middle';

    // Top & left column headers
    for (let i = 0; i < n; i++) {
      const label = truncateLabel(columns[i]);
      const cx = LABEL_LEFT_PX + i * cellSize + cellSize / 2;
      ctx.fillStyle = textColor;
      ctx.textAlign = 'center';
      ctx.fillText(label, cx, LABEL_TOP_PX - 14);

      const ry = LABEL_TOP_PX + i * cellSize + cellSize / 2;
      ctx.textAlign = 'right';
      ctx.fillText(label, LABEL_LEFT_PX - 8, ry);
    }

    // Matrix cells
    for (let r = 0; r < n; r++) {
      for (let c = 0; c < n; c++) {
        const cell = matrix[r][c];
        const x = LABEL_LEFT_PX + c * cellSize;
        const y = LABEL_TOP_PX + r * cellSize;
        if (cell.isDiagonal) {
          const { bg, fg } = interpolateDivergingColor(1, isDark);
          ctx.fillStyle = bg;
          ctx.fillRect(x, y, cellSize, cellSize);
          ctx.fillStyle = fg;
          ctx.textAlign = 'center';
          ctx.fillText('1.00', x + cellSize / 2, y + cellSize / 2);
        } else if (cell.correlation) {
          const val = cell.correlation.observedR;
          const { bg, fg } = interpolateDivergingColor(val, isDark);
          ctx.fillStyle = bg;
          ctx.fillRect(x, y, cellSize, cellSize);
          if (cellSize >= 34) {
            ctx.fillStyle = fg;
            ctx.textAlign = 'center';
            ctx.fillText(val.toFixed(2), x + cellSize / 2, y + cellSize / 2);
          }
        } else {
          ctx.fillStyle = emptyBg;
          ctx.fillRect(x, y, cellSize, cellSize);
          ctx.fillStyle = mutedText;
          ctx.textAlign = 'center';
          ctx.fillText('—', x + cellSize / 2, y + cellSize / 2);
        }
        ctx.strokeStyle = gridBorder;
        ctx.lineWidth = 1;
        ctx.strokeRect(x + 0.5, y + 0.5, cellSize - 1, cellSize - 1);
      }
    }

    // Active focus/selection ring
    if (activeCoord.row < n && activeCoord.col < n) {
      const fx = LABEL_LEFT_PX + activeCoord.col * cellSize;
      const fy = LABEL_TOP_PX + activeCoord.row * cellSize;
      ctx.strokeStyle = isDark ? '#91a7ff' : '#364fc7';
      ctx.lineWidth = 2.5;
      ctx.strokeRect(fx + 1.5, fy + 1.5, cellSize - 3, cellSize - 3);
    }

    // Diverging legend bar
    const legendY = LABEL_TOP_PX + gridPx + 12;
    const legendW = Math.max(120, Math.min(220, gridPx));
    const legendX = LABEL_LEFT_PX;
    const steps = 24;
    const stepW = legendW / steps;
    for (let s = 0; s < steps; s++) {
      const rVal = -1 + (2 * s) / (steps - 1);
      ctx.fillStyle = interpolateDivergingColor(rVal, isDark).bg;
      ctx.fillRect(legendX + s * stepW, legendY, stepW + 0.5, 10);
    }
    ctx.strokeStyle = gridBorder;
    ctx.lineWidth = 1;
    ctx.strokeRect(legendX, legendY, legendW, 10);
    ctx.fillStyle = mutedText;
    ctx.font = '10px system-ui, sans-serif';
    ctx.textAlign = 'left';
    ctx.fillText('-1.0', legendX, legendY + 20);
    ctx.textAlign = 'center';
    ctx.fillText('0.0', legendX + legendW / 2, legendY + 20);
    ctx.textAlign = 'right';
    ctx.fillText('+1.0', legendX + legendW, legendY + 20);
  }, [showAccessibleTable, n, canvasW, canvasH, cellSize, gridPx, columns, matrix, activeCoord, isDark]);

  if (correlations.length === 0 || n === 0) return null;

  const activeCell = matrix[activeCoord.row]?.[activeCoord.col] ?? null;
  const readout = formatCellReadout(activeCell);

  function handleCanvasKeyDown(e: KeyboardEvent<HTMLCanvasElement>) {
    if (n === 0) return;
    let nextRow = activeCoord.row;
    let nextCol = activeCoord.col;
    if (e.key === 'ArrowRight') nextCol = Math.min(n - 1, activeCoord.col + 1);
    else if (e.key === 'ArrowLeft') nextCol = Math.max(0, activeCoord.col - 1);
    else if (e.key === 'ArrowDown') nextRow = Math.min(n - 1, activeCoord.row + 1);
    else if (e.key === 'ArrowUp') nextRow = Math.max(0, activeCoord.row - 1);
    else if (e.key === 'Home') nextCol = 0;
    else if (e.key === 'End') nextCol = n - 1;
    else return;
    e.preventDefault();
    setActiveCoord({ row: nextRow, col: nextCol });
  }

  function handleCanvasClick(e: MouseEvent<HTMLCanvasElement>) {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const rect = canvas.getBoundingClientRect();
    const scaleX = rect.width > 0 ? canvasW / rect.width : 1;
    const scaleY = rect.height > 0 ? canvasH / rect.height : 1;
    const x = (e.clientX - rect.left) * scaleX;
    const y = (e.clientY - rect.top) * scaleY;
    const col = Math.floor((x - LABEL_LEFT_PX) / cellSize);
    const row = Math.floor((y - LABEL_TOP_PX) / cellSize);
    if (row >= 0 && row < n && col >= 0 && col < n) {
      setActiveCoord({ row, col });
    }
  }

  return (
    <Paper withBorder p="xs" radius="sm" data-testid="correlation-heatmap-panel">
      <Stack gap="xs">
        <Group justify="space-between" align="center" wrap="wrap" gap="xs">
          <Group gap="xs" wrap="wrap">
            <Text size="xs" fw={700}>
              {title}
            </Text>
            <Badge size="xs" variant="light" color="indigo">
              {activeTable}
            </Badge>
            {tableNames.length > 1 && (
              <Select
                size="xs"
                aria-label="Heatmap table"
                w={180}
                data={tableNames}
                value={activeTable}
                allowDeselect={false}
                onChange={(v) => v && setSelectedTable(v)}
              />
            )}
          </Group>
          <Button
            size="compact-xs"
            variant="default"
            aria-pressed={showAccessibleTable}
            leftSection={
              showAccessibleTable ? <Grid3x3 size={12} aria-hidden="true" /> : <Table2 size={12} aria-hidden="true" />
            }
            onClick={() => setShowAccessibleTable((prev) => !prev)}
          >
            {showAccessibleTable ? 'Show Heatmap Canvas' : 'Show Accessible Matrix Table'}
          </Button>
        </Group>

        {!showAccessibleTable ? (
          <Stack gap={6}>
            <div style={{ overflowX: 'auto' }}>
              <canvas
                ref={canvasRef}
                tabIndex={0}
                role="img"
                aria-label={`Correlation heatmap for ${activeTable}. ${readout}. Use arrow keys to inspect cells.`}
                onKeyDown={handleCanvasKeyDown}
                onClick={handleCanvasClick}
                style={{
                  width: canvasW,
                  height: canvasH,
                  display: 'block',
                  cursor: 'pointer',
                  borderRadius: 4,
                  outlineOffset: 2,
                }}
              />
            </div>
            <Text size="xs" c="dimmed" ff="monospace" aria-live="polite" data-testid="correlation-heatmap-readout">
              {readout}
            </Text>
          </Stack>
        ) : (
          <section
            // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
            tabIndex={0}
            aria-label={`Accessible correlation matrix region for ${activeTable}`}
            style={{ overflowX: 'auto' }}
          >
            <Table striped withTableBorder fz="xs" aria-label={`Accessible correlation matrix for ${activeTable}`}>
              <Table.Thead>
                <Table.Tr>
                  <Table.Th scope="col">Column</Table.Th>
                  {columns.map((col) => (
                    <Table.Th key={col} scope="col" ff="monospace">
                      {col}
                    </Table.Th>
                  ))}
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {matrix.map((rowCells, r) => (
                  <Table.Tr key={columns[r]}>
                    <Table.Th scope="row" ff="monospace">
                      {columns[r]}
                    </Table.Th>
                    {rowCells.map((cell, c) => (
                      <Table.Td key={columns[c]} ff="monospace">
                        {cell.isDiagonal ? (
                          '1.00'
                        ) : cell.correlation ? (
                          <span title={`Target ${cell.correlation.targetR.toFixed(2)}, ${cell.correlation.status}`}>
                            {cell.correlation.observedR.toFixed(2)}{' '}
                            <Text span size="10px" c="dimmed">
                              (t={cell.correlation.targetR.toFixed(2)})
                            </Text>
                          </span>
                        ) : (
                          '—'
                        )}
                      </Table.Td>
                    ))}
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </section>
        )}
      </Stack>
    </Paper>
  );
}
