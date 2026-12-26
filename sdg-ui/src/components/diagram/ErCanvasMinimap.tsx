import type { Node } from '@xyflow/react';
import { forwardRef, useEffect, useImperativeHandle, useMemo, useRef } from 'react';
import type { ErViewport } from './ErCanvasEdgesLayer';
import type { ErAnyNodeData } from './erDagLayoutEngine';
import { ER_CARD_WIDTH } from './erGraphMetrics';

export interface ErCanvasMinimapHandle {
  redraw: (viewport: ErViewport, containerWidth: number, containerHeight: number) => void;
}

export interface ErCanvasMinimapProps {
  nodes: Node<ErAnyNodeData>[];
  isDark: boolean;
  onJumpToWorld: (worldX: number, worldY: number) => void;
}

const MINI_W = 164;
const MINI_H = 108;
const PAD = 8;

/**
 * High-speed <canvas> minimap for large graphs (> 48 nodes).
 * Avoids mounting 500-3,000 unculled SVG <rect> elements inside @xyflow/react's MiniMap.
 */
export const ErCanvasMinimap = forwardRef<ErCanvasMinimapHandle, ErCanvasMinimapProps>(function ErCanvasMinimap(
  { nodes, isDark, onJumpToWorld },
  ref
) {
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const vpRef = useRef<{ vp: ErViewport; cw: number; ch: number }>({
    vp: { x: 0, y: 0, zoom: 1 },
    cw: 1200,
    ch: 700,
  });

  const bounds = useMemo(() => {
    let minX = Infinity;
    let minY = Infinity;
    let maxX = -Infinity;
    let maxY = -Infinity;
    for (const n of nodes) {
      const w = n.width ?? ER_CARD_WIDTH;
      const h = n.height ?? 160;
      if (n.position.x < minX) minX = n.position.x;
      if (n.position.y < minY) minY = n.position.y;
      if (n.position.x + w > maxX) maxX = n.position.x + w;
      if (n.position.y + h > maxY) maxY = n.position.y + h;
    }
    if (!Number.isFinite(minX)) return { minX: 0, minY: 0, spanW: 1000, spanH: 600, scale: 0.1 };
    const spanW = Math.max(400, maxX - minX);
    const spanH = Math.max(300, maxY - minY);
    const scale = Math.min((MINI_W - PAD * 2) / spanW, (MINI_H - PAD * 2) / spanH);
    return { minX, minY, spanW, spanH, scale };
  }, [nodes]);

  const stateRef = useRef({ nodes, isDark, bounds });
  stateRef.current = { nodes, isDark, bounds };

  const renderCanvas = useRef(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const ctx = typeof canvas.getContext === 'function' ? canvas.getContext('2d') : null;
    if (!ctx) return;

    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const pxW = Math.round(MINI_W * dpr);
    const pxH = Math.round(MINI_H * dpr);
    if (canvas.width !== pxW || canvas.height !== pxH) {
      canvas.width = pxW;
      canvas.height = pxH;
    }
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, MINI_W, MINI_H);

    const { nodes: curNodes, isDark: dark, bounds: b } = stateRef.current;
    const { vp, cw, ch } = vpRef.current;
    const ox = PAD + (MINI_W - PAD * 2 - b.spanW * b.scale) / 2;
    const oy = PAD + (MINI_H - PAD * 2 - b.spanH * b.scale) / 2;

    // Schema frames first
    ctx.fillStyle = dark ? 'rgba(99, 102, 241, 0.14)' : 'rgba(99, 102, 241, 0.08)';
    ctx.strokeStyle = dark ? 'rgba(129, 140, 248, 0.3)' : 'rgba(99, 102, 241, 0.25)';
    ctx.lineWidth = 1;
    for (const n of curNodes) {
      if (n.type !== 'erSchemaGroup') continue;
      const x = ox + (n.position.x - b.minX) * b.scale;
      const y = oy + (n.position.y - b.minY) * b.scale;
      const w = (n.width ?? 300) * b.scale;
      const h = (n.height ?? 92) * b.scale;
      ctx.fillRect(x, y, w, h);
      ctx.strokeRect(x, y, w, h);
    }

    // Table cards
    ctx.fillStyle = dark ? '#818cf8' : '#4f46e5';
    for (const n of curNodes) {
      if (n.type === 'erSchemaGroup') continue;
      const x = ox + (n.position.x - b.minX) * b.scale;
      const y = oy + (n.position.y - b.minY) * b.scale;
      const w = Math.max(2, (n.width ?? ER_CARD_WIDTH) * b.scale);
      const h = Math.max(2, (n.height ?? 160) * b.scale);
      ctx.fillRect(x, y, w, h);
    }

    // Viewport rectangle
    const z = Math.max(0.05, vp.zoom);
    const vx = ox + (-vp.x / z - b.minX) * b.scale;
    const vy = oy + (-vp.y / z - b.minY) * b.scale;
    const vw = (cw / z) * b.scale;
    const vh = (ch / z) * b.scale;
    ctx.strokeStyle = dark ? '#e4e4e7' : '#0f172a';
    ctx.lineWidth = 1.5;
    ctx.strokeRect(vx, vy, vw, vh);
  });

  useImperativeHandle(ref, () => ({
    redraw: (vp, cw, ch) => {
      vpRef.current = { vp, cw, ch };
      renderCanvas.current();
    },
  }));

  useEffect(() => {
    renderCanvas.current();
  });

  const jumpFromPointer = (clientX: number, clientY: number) => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const rect = canvas.getBoundingClientRect();
    const px = clientX - rect.left;
    const py = clientY - rect.top;
    const b = stateRef.current.bounds;
    const ox = PAD + (MINI_W - PAD * 2 - b.spanW * b.scale) / 2;
    const oy = PAD + (MINI_H - PAD * 2 - b.spanH * b.scale) / 2;
    const worldX = (px - ox) / b.scale + b.minX;
    const worldY = (py - oy) / b.scale + b.minY;
    onJumpToWorld(worldX, worldY);
  };

  const draggingRef = useRef(false);

  return (
    <canvas
      ref={canvasRef}
      width={MINI_W}
      height={MINI_H}
      aria-label="ER graph minimap — click or drag to navigate"
      className="sdg-er-minimap"
      style={{ width: MINI_W, height: MINI_H }}
      onPointerDown={(e) => {
        draggingRef.current = true;
        e.currentTarget.setPointerCapture?.(e.pointerId);
        jumpFromPointer(e.clientX, e.clientY);
      }}
      onPointerMove={(e) => {
        if (!draggingRef.current) return;
        jumpFromPointer(e.clientX, e.clientY);
      }}
      onPointerUp={() => {
        draggingRef.current = false;
      }}
    />
  );
});
