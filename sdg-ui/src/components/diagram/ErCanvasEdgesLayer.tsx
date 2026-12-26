import type { Edge } from '@xyflow/react';
import { forwardRef, useEffect, useImperativeHandle, useMemo, useRef } from 'react';
import type { EdgeMeta } from './erGraphMetrics';

export interface ErViewport {
  x: number;
  y: number;
  zoom: number;
}

export interface ErCanvasEdgesHandle {
  redraw: (viewport: ErViewport) => void;
  hitTest: (worldX: number, worldY: number, zoom: number) => Edge<EdgeMeta> | null;
}

interface CompiledEdge {
  edge: Edge<EdgeMeta>;
  sx: number;
  sy: number;
  cx1: number;
  cy1: number;
  cx2: number;
  cy2: number;
  tx: number;
  ty: number;
  midX: number;
  midY: number;
  cross: boolean;
  suppressedHub: boolean;
  isMeta: boolean;
}

const HASH_CELL = 128;

function sampleCubicPoint(e: CompiledEdge, t: number): { x: number; y: number } {
  const mt = 1 - t;
  const x = mt * mt * mt * e.sx + 3 * mt * mt * t * e.cx1 + 3 * mt * t * t * e.cx2 + t * t * t * e.tx;
  const y = mt * mt * mt * e.sy + 3 * mt * mt * t * e.cy1 + 3 * mt * t * t * e.cy2 + t * t * t * e.ty;
  return { x, y };
}

function buildCompiledEdge(edge: Edge<EdgeMeta>): CompiledEdge | null {
  const m = edge.data;
  if (!m || m.sourceX == null || m.sourceY == null || m.targetX == null || m.targetY == null) return null;
  const sx = m.sourceX;
  const sy = m.sourceY;
  const tx = m.targetX;
  const ty = m.targetY;
  if (m.isSelf) {
    const loop = 64;
    return {
      edge,
      sx,
      sy,
      cx1: sx + loop,
      cy1: sy - 24,
      cx2: tx + loop,
      cy2: ty + 24,
      tx,
      ty,
      midX: Math.max(sx, tx) + loop * 0.75,
      midY: (sy + ty) / 2,
      cross: m.crossSource,
      suppressedHub: Boolean(m.isSuppressedHubEdge),
      isMeta: Boolean(m.isMetaEdge),
    };
  }
  const dx = Math.abs(tx - sx);
  const ctrl = Math.max(48, Math.min(220, dx * 0.45));
  const cx1 = sx + ctrl;
  const cx2 = tx - ctrl;
  const e: CompiledEdge = {
    edge,
    sx,
    sy,
    cx1,
    cy1: sy,
    cx2,
    cy2: ty,
    tx,
    ty,
    midX: (sx + tx) / 2,
    midY: (sy + ty) / 2,
    cross: m.crossSource,
    suppressedHub: Boolean(m.isSuppressedHubEdge),
    isMeta: Boolean(m.isMetaEdge),
  };
  const mid = sampleCubicPoint(e, 0.5);
  e.midX = mid.x;
  e.midY = mid.y;
  return e;
}

function appendArrowHead(path: Path2D, tx: number, ty: number, size: number) {
  path.moveTo(tx, ty);
  path.lineTo(tx - size, ty - size * 0.55);
  path.lineTo(tx - size, ty + size * 0.55);
  path.closePath();
}

export interface ErCanvasEdgesLayerProps {
  edges: Edge<EdgeMeta>[];
  isDark: boolean;
  activeNodeId: string | null;
  activeEdgeId: string | null;
  showColumnLabels: boolean;
  initialViewport: ErViewport;
}

export const ErCanvasEdgesLayer = forwardRef<ErCanvasEdgesHandle, ErCanvasEdgesLayerProps>(function ErCanvasEdgesLayer(
  { edges, isDark, activeNodeId, activeEdgeId, showColumnLabels, initialViewport },
  ref
) {
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const viewportRef = useRef<ErViewport>(initialViewport);

  const compiled = useMemo(() => {
    const list: CompiledEdge[] = [];
    const spatial = new Map<string, CompiledEdge[]>();
    const hasPath2D = typeof Path2D !== 'undefined';
    const solidPath = hasPath2D ? new Path2D() : null;
    const dashedPath = hasPath2D ? new Path2D() : null;
    const arrowsSolid = hasPath2D ? new Path2D() : null;
    const arrowsDashed = hasPath2D ? new Path2D() : null;

    for (const edge of edges) {
      const c = buildCompiledEdge(edge);
      if (!c) continue;
      list.push(c);

      if (!c.suppressedHub) {
        const targetPath = c.cross ? dashedPath : solidPath;
        const targetArrow = c.cross ? arrowsDashed : arrowsSolid;
        targetPath?.moveTo(c.sx, c.sy);
        targetPath?.bezierCurveTo(c.cx1, c.cy1, c.cx2, c.cy2, c.tx, c.ty);
        appendArrowHead(targetArrow ?? new Path2D(), c.tx, c.ty, 7);

        // Sample 9 points into a 128px spatial hash grid for < 0.03ms pointer hit-testing.
        for (let s = 0; s <= 8; s++) {
          const p = sampleCubicPoint(c, s / 8);
          const key = `${Math.floor(p.x / HASH_CELL)},${Math.floor(p.y / HASH_CELL)}`;
          let bucket = spatial.get(key);
          if (!bucket) {
            bucket = [];
            spatial.set(key, bucket);
          }
          if (!bucket.includes(c)) bucket.push(c);
        }
      }
    }

    return { list, spatial, solidPath, dashedPath, arrowsSolid, arrowsDashed };
  }, [edges]);

  const stateRef = useRef({ compiled, isDark, activeNodeId, activeEdgeId, showColumnLabels });
  stateRef.current = { compiled, isDark, activeNodeId, activeEdgeId, showColumnLabels };

  const drawFrame = useRef((vp: ErViewport) => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const ctx = typeof canvas.getContext === 'function' ? canvas.getContext('2d') : null;
    if (!ctx) return;

    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const cssW = canvas.clientWidth || canvas.parentElement?.clientWidth || 1;
    const cssH = canvas.clientHeight || canvas.parentElement?.clientHeight || 1;
    const pxW = Math.round(cssW * dpr);
    const pxH = Math.round(cssH * dpr);
    if (canvas.width !== pxW || canvas.height !== pxH) {
      canvas.width = pxW;
      canvas.height = pxH;
    }

    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, cssW, cssH);

    const {
      compiled: cur,
      isDark: dark,
      activeNodeId: actNode,
      activeEdgeId: actEdge,
      showColumnLabels: showCols,
    } = stateRef.current;
    const zoom = Math.max(0.05, vp.zoom);
    ctx.save();
    ctx.translate(vp.x, vp.y);
    ctx.scale(zoom, zoom);

    const baseWidth = Math.max(1.1, Math.min(3.5, 1.5 / Math.max(zoom, 0.35)));
    const hasFocus = actNode != null || actEdge != null;
    const solidColor = dark ? '#818cf8' : '#6366f1';
    const crossColor = '#10b981';

    if (cur.solidPath) {
      ctx.globalAlpha = hasFocus ? 0.14 : 0.72;
      ctx.lineWidth = baseWidth;
      ctx.strokeStyle = solidColor;
      ctx.setLineDash([]);
      ctx.stroke(cur.solidPath);
      if (zoom >= 0.4 && cur.arrowsSolid) {
        ctx.fillStyle = solidColor;
        ctx.fill(cur.arrowsSolid);
      }
    }
    if (cur.dashedPath) {
      ctx.globalAlpha = hasFocus ? 0.14 : 0.85;
      ctx.lineWidth = baseWidth * 1.15;
      ctx.strokeStyle = crossColor;
      ctx.setLineDash([7, 5]);
      ctx.stroke(cur.dashedPath);
      ctx.setLineDash([]);
      if (zoom >= 0.4 && cur.arrowsDashed) {
        ctx.fillStyle = crossColor;
        ctx.fill(cur.arrowsDashed);
      }
    }

    // Overdraw O(degree) focused incident edges (including raycasted Star-Hub wires) at full opacity.
    if (hasFocus) {
      ctx.globalAlpha = 1;
      for (const c of cur.list) {
        const isActive =
          (actEdge != null && c.edge.id === actEdge) ||
          (actNode != null && (c.edge.source === actNode || c.edge.target === actNode));
        if (!isActive) continue;
        ctx.beginPath();
        ctx.moveTo(c.sx, c.sy);
        ctx.bezierCurveTo(c.cx1, c.cy1, c.cx2, c.cy2, c.tx, c.ty);
        ctx.strokeStyle = c.cross ? crossColor : solidColor;
        ctx.lineWidth = Math.max(2.2, 2.5 / Math.max(zoom, 0.45));
        ctx.setLineDash(c.cross || c.suppressedHub ? [6, 4] : []);
        ctx.stroke();
        ctx.setLineDash([]);
      }
    }

    // Draw crisp pill labels only for meta-edges, active edges, or zoomed-in FK label mode.
    if (zoom >= 0.55 || hasFocus) {
      ctx.font = '600 10.5px ui-monospace, SFMono-Regular, Menlo, monospace';
      ctx.textAlign = 'center';
      ctx.textBaseline = 'middle';
      for (const c of cur.list) {
        const isActive =
          (actEdge != null && c.edge.id === actEdge) ||
          (actNode != null && (c.edge.source === actNode || c.edge.target === actNode));
        if (!c.isMeta && !isActive && (!showCols || c.suppressedHub || zoom < 0.72)) continue;
        const label = String(
          isActive || showCols ? (c.edge.data?.columnPairLabel ?? c.edge.label ?? '') : (c.edge.label ?? '')
        );
        if (!label) continue;
        const textW = ctx.measureText(label).width;
        const bw = textW + 12;
        const bh = 18;
        ctx.globalAlpha = 0.96;
        ctx.fillStyle = dark ? '#181b22' : '#ffffff';
        ctx.strokeStyle = c.cross ? crossColor : dark ? '#3f4554' : '#cbd5e1';
        ctx.lineWidth = 1;
        ctx.beginPath();
        ctx.roundRect(c.midX - bw / 2, c.midY - bh / 2, bw, bh, 5);
        ctx.fill();
        ctx.stroke();
        ctx.fillStyle = dark ? '#e4e4e7' : '#27272a';
        ctx.fillText(label, c.midX, c.midY + 0.5);
      }
    }

    ctx.restore();
  });

  useImperativeHandle(ref, () => ({
    redraw: (vp) => {
      viewportRef.current = vp;
      drawFrame.current(vp);
    },
    hitTest: (worldX, worldY, zoom) => {
      const threshold = Math.max(8, 12 / Math.max(zoom, 0.25));
      const threshSq = threshold * threshold;
      const cx = Math.floor(worldX / HASH_CELL);
      const cy = Math.floor(worldY / HASH_CELL);
      let best: CompiledEdge | null = null;
      let bestDistSq = threshSq;
      for (let ox = -1; ox <= 1; ox++) {
        for (let oy = -1; oy <= 1; oy++) {
          const bucket = stateRef.current.compiled.spatial.get(`${cx + ox},${cy + oy}`);
          if (!bucket) continue;
          for (const c of bucket) {
            for (let s = 0; s <= 12; s++) {
              const p = sampleCubicPoint(c, s / 12);
              const dSq = (p.x - worldX) ** 2 + (p.y - worldY) ** 2;
              if (dSq < bestDistSq) {
                bestDistSq = dSq;
                best = c;
              }
            }
          }
        }
      }
      return best?.edge ?? null;
    },
  }));

  useEffect(() => {
    drawFrame.current(viewportRef.current);
  });

  return (
    <canvas
      ref={canvasRef}
      className="sdg-er-canvas-edges"
      style={{
        position: 'absolute',
        inset: 0,
        width: '100%',
        height: '100%',
        pointerEvents: 'none',
        zIndex: 1,
      }}
    />
  );
});
