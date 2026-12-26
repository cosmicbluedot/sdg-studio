import type { Edge, Node } from '@xyflow/react';
import { formatSqlType } from '../../utils/sqlTypeFormat';
import { DEFAULT_VISIBLE_COLS, type EdgeMeta, type LayoutDirection, type TableNodeData } from './erGraphMetrics';

function computeNodeCardHeight(node: Node): { cardH: number; rulesH: number } {
  const d = node.data as TableNodeData | undefined;
  if (!d?.table) return { cardH: 206, rulesH: 0 };
  const cols = d.expanded ? d.table.columns : d.table.columns.slice(0, DEFAULT_VISIBLE_COLS);
  const hasToggle = !d.expanded && d.table.columns.length > DEFAULT_VISIBLE_COLS;
  const rulesH = d.showRulesOverlay && d.ruleChips?.length ? 24 : 0;
  return { cardH: 54 + rulesH + cols.length * 22 + (hasToggle ? 24 : 0), rulesH };
}

export function buildErDiagramSvg(
  liveNodes: Node[],
  edges: Edge<EdgeMeta>[],
  direction: LayoutDirection
): string | null {
  const tableNodes = liveNodes.filter((n) => Boolean((n.data as TableNodeData | undefined)?.table));
  if (tableNodes.length === 0) return null;
  const W = 288;
  const heights = new Map<string, { cardH: number; rulesH: number }>();
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  for (const n of tableNodes) {
    const dim = computeNodeCardHeight(n);
    heights.set(n.id, dim);
    minX = Math.min(minX, n.position.x);
    minY = Math.min(minY, n.position.y);
    maxX = Math.max(maxX, n.position.x + W);
    maxY = Math.max(maxY, n.position.y + dim.cardH);
  }
  const pad = 48;
  const vbW = Math.max(400, maxX - minX + pad * 2);
  const vbH = Math.max(300, maxY - minY + pad * 2);
  const esc = (s: string) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  const posById = new Map(tableNodes.map((n) => [n.id, n.position]));

  const svgEdges = edges
    .map((e) => {
      const p1 = posById.get(e.source);
      const p2 = posById.get(e.target);
      if (!p1 || !p2) return '';
      const h1 = heights.get(e.source)?.cardH ?? 206;
      const x1 = direction === 'LR' ? p1.x + W : p1.x + W / 2;
      const y1 = direction === 'LR' ? p1.y + 80 : p1.y + h1;
      const x2 = direction === 'LR' ? p2.x : p2.x + W / 2;
      const y2 = direction === 'LR' ? p2.y + 80 : p2.y;
      const mx = (x1 + x2) / 2;
      const my = (y1 + y2) / 2;
      const color = typeof e.style?.stroke === 'string' && e.style.stroke ? e.style.stroke : '#6366f1';
      const dash = e.style?.strokeDasharray ? `stroke-dasharray="${e.style.strokeDasharray}"` : '';
      return (
        `<path d="M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}" fill="none" stroke="${color}" stroke-width="2" ${dash} marker-end="url(#arrow)" />` +
        (e.label
          ? `<rect x="${mx - 58}" y="${my - 11}" width="116" height="20" rx="5" fill="#ffffff" stroke="${color}" /><text x="${mx}" y="${my + 3}" text-anchor="middle" font-size="10" font-family="monospace" fill="#1e293b">${esc(String(e.label))}</text>`
          : '')
      );
    })
    .join('\n');

  const svgNodes = tableNodes
    .map((n) => {
      const d = n.data as TableNodeData;
      const { cardH, rulesH } = heights.get(n.id) ?? { cardH: 206, rulesH: 0 };
      const cols = d.expanded ? d.table.columns : d.table.columns.slice(0, DEFAULT_VISIBLE_COLS);
      const hiddenCount = Math.max(0, d.table.columns.length - DEFAULT_VISIBLE_COLS);
      const rows = cols
        .map(
          (c, i) =>
            `<text x="${n.position.x + 12}" y="${n.position.y + 68 + rulesH + i * 22}" font-size="11" font-family="monospace" fill="#1e293b">${esc(c.name)}</text>` +
            `<text x="${n.position.x + W - 12}" y="${n.position.y + 68 + rulesH + i * 22}" text-anchor="end" font-size="10" font-family="monospace" fill="#64748b">${esc(formatSqlType(c, { lowercase: true }))}</text>`
        )
        .join('');
      const moreRow =
        !d.expanded && hiddenCount > 0
          ? `<text x="${n.position.x + 12}" y="${n.position.y + 68 + rulesH + cols.length * 22}" font-size="10" font-family="sans-serif" fill="#64748b">+${hiddenCount} more column${hiddenCount === 1 ? '' : 's'}</text>`
          : '';
      return (
        `<g><rect x="${n.position.x}" y="${n.position.y}" width="${W}" height="${cardH}" rx="10" fill="#ffffff" stroke="#d4d4d8" stroke-width="1.5" />` +
        `<rect x="${n.position.x}" y="${n.position.y}" width="${W}" height="46" rx="10" fill="#eef2ff" />` +
        `<text x="${n.position.x + 12}" y="${n.position.y + 18}" font-size="10" font-family="sans-serif" fill="#4f46e5">${esc(d.table.id.dataSource ?? d.table.id.schema ?? '')}</text>` +
        `<text x="${n.position.x + 12}" y="${n.position.y + 36}" font-size="13" font-weight="700" font-family="sans-serif" fill="#09090b">${esc(d.table.id.name)}</text>${rows}${moreRow}</g>`
      );
    })
    .join('\n');

  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="${minX - pad} ${minY - pad} ${vbW} ${vbH}" width="${vbW}" height="${vbH}" style="background:#fafafa"><defs><marker id="arrow" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path d="M 0 0 L 10 5 L 0 10 z" fill="#6366f1"/></marker></defs>${svgEdges}${svgNodes}</svg>`;
}

export function downloadErDiagramSvg(
  workspace: string,
  liveNodes: Node[],
  edges: Edge<EdgeMeta>[],
  direction: LayoutDirection
): void {
  const svg = buildErDiagramSvg(liveNodes, edges, direction);
  if (!svg) return;
  const blob = new Blob([svg], { type: 'image/svg+xml;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `${workspace}-er-diagram.svg`;
  a.click();
  URL.revokeObjectURL(url);
}
