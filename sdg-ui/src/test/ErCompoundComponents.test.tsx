import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen } from '@testing-library/react';
import { ReactFlowProvider } from '@xyflow/react';
import { createRef } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { type ErCanvasEdgesHandle, ErCanvasEdgesLayer } from '../components/diagram/ErCanvasEdgesLayer';
import { type ErCanvasMinimapHandle, ErCanvasMinimap } from '../components/diagram/ErCanvasMinimap';
import { ErSchemaGroupNode } from '../components/diagram/ErSchemaGroupNode';
import { ErSpatialHudBar } from '../components/diagram/ErSpatialHudBar';
import type { TableDef } from '../types';

const SAMPLE_TABLE: TableDef = {
  id: { dataSource: 'pg', schema: 'erp_core', name: 'tenants' },
  columns: [],
  primaryKeyColumns: ['id'],
  foreignKeys: [],
  checkConstraints: [],
};

class MockPath2D {
  moveTo = vi.fn();
  lineTo = vi.fn();
  bezierCurveTo = vi.fn();
  closePath = vi.fn();
}

describe('ER Compound Diagram UI components', () => {
  it('renders ErSchemaGroupNode expanded and collapsed states and fires callbacks', () => {
    const onToggleGroup = vi.fn();
    const onFitGroup = vi.fn();

    const baseProps = {
      id: 'group:erp_core',
      type: 'erSchemaGroup',
      selected: false,
      dragging: false,
      draggable: false,
      selectable: false,
      deletable: false,
      isConnectable: false,
      zIndex: 0,
      positionAbsoluteX: 0,
      positionAbsoluteY: 0,
    };

    const { rerender } = render(
      <MantineProvider env="test">
        <ReactFlowProvider>
          <ErSchemaGroupNode
            {...baseProps}
            data={{
              groupKey: 'schema:erp_core',
              label: 'erp_core',
              subtitle: 'Core entities',
              accentColor: 'indigo',
              tableCount: 12,
              externalFkCount: 5,
              collapsed: false,
              isStandaloneTray: false,
              isHubLane: false,
              frameWidth: 640,
              frameHeight: 420,
              onToggleGroup,
              onFitGroup,
            }}
          />
        </ReactFlowProvider>
      </MantineProvider>
    );

    expect(screen.getByText('erp_core')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Fit erp_core group/i }));
    expect(onFitGroup).toHaveBeenCalledWith('schema:erp_core');
    fireEvent.click(screen.getByRole('button', { name: /Collapse erp_core group/i }));
    expect(onToggleGroup).toHaveBeenCalledWith('schema:erp_core');

    rerender(
      <MantineProvider env="test">
        <ReactFlowProvider>
          <ErSchemaGroupNode
            {...baseProps}
            data={{
              groupKey: 'schema:erp_core',
              label: 'erp_core',
              subtitle: undefined,
              accentColor: 'indigo',
              tableCount: 12,
              externalFkCount: 5,
              collapsed: true,
              isStandaloneTray: false,
              isHubLane: false,
              frameWidth: 288,
              frameHeight: 84,
              onToggleGroup,
              onFitGroup,
            }}
          />
        </ReactFlowProvider>
      </MantineProvider>
    );

    expect(screen.getByText(/12 tables/i)).toBeVisible();
    expect(screen.getByText(/5 cross-group FKs/i)).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Expand erp_core schema group/i }));
    expect(onToggleGroup).toHaveBeenCalledTimes(2);
  });

  it('renders ErSpatialHudBar and handles Back, hop toggles, Pin Cone, and Clear', () => {
    const onJumpBack = vi.fn();
    const onSetConeHops = vi.fn();
    const onClearCone = vi.fn();
    const onUpdateProjectScope = vi.fn();
    const tableById = new Map([['pg::erp_core.tenants', SAMPLE_TABLE]]);
    const visibleTableIds = new Set(['pg::erp_core.tenants', 'pg::erp_core.orders']);

    const { rerender } = render(
      <MantineProvider env="test">
        <ErSpatialHudBar
          backTrailId={null}
          lineageCone={null}
          visibleTableIds={visibleTableIds}
          tableById={tableById}
          canEdit
          onJumpBack={onJumpBack}
          onSetConeHops={onSetConeHops}
          onClearCone={onClearCone}
        />
      </MantineProvider>
    );
    expect(screen.queryByRole('button', { name: /Clear/i })).not.toBeInTheDocument();

    rerender(
      <MantineProvider env="test">
        <ErSpatialHudBar
          backTrailId="pg::erp_core.tenants"
          lineageCone={{ anchorId: 'pg::erp_core.tenants', hops: 1 }}
          visibleTableIds={visibleTableIds}
          tableById={tableById}
          canEdit
          onUpdateProjectScope={onUpdateProjectScope}
          onJumpBack={onJumpBack}
          onSetConeHops={onSetConeHops}
          onClearCone={onClearCone}
        />
      </MantineProvider>
    );

    fireEvent.click(screen.getByRole('button', { name: /Back to tenants/i }));
    expect(onJumpBack).toHaveBeenCalledWith('pg::erp_core.tenants');
    fireEvent.click(screen.getByRole('button', { name: '±2 Hops' }));
    expect(onSetConeHops).toHaveBeenCalledWith(2);
    fireEvent.click(screen.getByRole('button', { name: /Pin Cone \(2\)/i }));
    expect(onUpdateProjectScope).toHaveBeenCalledWith(['pg::erp_core.orders', 'pg::erp_core.tenants']);
    fireEvent.click(screen.getByRole('button', { name: 'Clear' }));
    expect(onClearCone).toHaveBeenCalledTimes(1);
  });

  it('mounts ErCanvasEdgesLayer and executes draw and hitTest with mocked Path2D & 2D context', () => {
    const prevPath2D = (globalThis as { Path2D?: unknown }).Path2D;
    (globalThis as { Path2D?: unknown }).Path2D = MockPath2D;

    const mockCtx = {
      setTransform: vi.fn(),
      clearRect: vi.fn(),
      save: vi.fn(),
      restore: vi.fn(),
      translate: vi.fn(),
      scale: vi.fn(),
      stroke: vi.fn(),
      fill: vi.fn(),
      beginPath: vi.fn(),
      moveTo: vi.fn(),
      bezierCurveTo: vi.fn(),
      setLineDash: vi.fn(),
      fillRect: vi.fn(),
      strokeRect: vi.fn(),
      roundRect: vi.fn(),
      fillText: vi.fn(),
      measureText: vi.fn(() => ({ width: 42 })),
      globalAlpha: 1,
      strokeStyle: '',
      fillStyle: '',
      lineWidth: 1,
      font: '',
      textAlign: 'center',
      textBaseline: 'middle',
    };
    const getContextSpy = vi
      .spyOn(HTMLCanvasElement.prototype, 'getContext')
      .mockReturnValue(mockCtx as unknown as CanvasRenderingContext2D);

    try {
      const ref = createRef<ErCanvasEdgesHandle>();
      render(
        <ErCanvasEdgesLayer
          ref={ref}
          edges={[
            {
              id: 'e1',
              source: 'pg::erp_core.tenants',
              target: 'pg::erp_core.orders',
              data: {
                sourceX: 100,
                sourceY: 100,
                targetX: 380,
                targetY: 180,
                crossSource: false,
                isSelf: false,
                isMetaEdge: false,
                colLabel: 'tenant_id',
                cardLabel: '1:N',
              },
            } as never,
            {
              id: 'e2',
              source: 'pg::erp_core.orders',
              target: 'pg::erp_core.orders',
              data: {
                sourceX: 380,
                sourceY: 180,
                targetX: 380,
                targetY: 220,
                crossSource: true,
                isSelf: true,
                isMetaEdge: false,
                colLabel: 'parent_id',
                cardLabel: '1:N',
              },
            } as never,
            {
              id: 'e3',
              source: 'group:a',
              target: 'group:b',
              data: {
                sourceX: 200,
                sourceY: 40,
                targetX: 500,
                targetY: 40,
                crossSource: false,
                isSelf: false,
                isMetaEdge: true,
                metaFkCount: 4,
              },
            } as never,
          ]}
          isDark={false}
          activeNodeId="pg::erp_core.tenants"
          activeEdgeId="e1"
          showColumnLabels
          initialViewport={{ x: 0, y: 0, zoom: 1 }}
        />
      );
      expect(ref.current).not.toBeNull();
      ref.current?.redraw({ x: 0, y: 0, zoom: 1 });
      expect(mockCtx.stroke).toHaveBeenCalled();
      expect(ref.current?.hitTest(100, 100, 1)?.id).toBe('e1');
      expect(ref.current?.hitTest(9999, 9999, 1)).toBeNull();
    } finally {
      getContextSpy.mockRestore();
      (globalThis as { Path2D?: unknown }).Path2D = prevPath2D;
    }
  });

  it('mounts ErCanvasMinimap and handles redraw and pointer drag navigation', () => {
    const mockCtx = {
      setTransform: vi.fn(),
      clearRect: vi.fn(),
      fillRect: vi.fn(),
      strokeRect: vi.fn(),
      fillStyle: '',
      strokeStyle: '',
      lineWidth: 1,
    };
    const getContextSpy = vi
      .spyOn(HTMLCanvasElement.prototype, 'getContext')
      .mockReturnValue(mockCtx as unknown as CanvasRenderingContext2D);
    const onJumpToWorld = vi.fn();

    try {
      const minimapRef = createRef<ErCanvasMinimapHandle>();
      render(
        <ErCanvasMinimap
          ref={minimapRef}
          nodes={[
            {
              id: 'group:erp_core',
              type: 'erSchemaGroup',
              position: { x: 0, y: 0 },
              width: 600,
              height: 400,
              data: {} as never,
            },
            {
              id: 'pg::erp_core.tenants',
              type: 'dbTable',
              position: { x: 40, y: 60 },
              width: 288,
              height: 160,
              data: {} as never,
            },
          ]}
          isDark
          onJumpToWorld={onJumpToWorld}
        />
      );
      minimapRef.current?.redraw({ x: -100, y: -50, zoom: 0.8 }, 1200, 700);
      expect(mockCtx.fillRect).toHaveBeenCalled();
      expect(mockCtx.strokeRect).toHaveBeenCalled();

      const canvas = screen.getByLabelText(/ER graph minimap/i);
      fireEvent.pointerDown(canvas, { clientX: 50, clientY: 40, pointerId: 1 });
      fireEvent.pointerMove(canvas, { clientX: 80, clientY: 60, pointerId: 1 });
      fireEvent.pointerUp(canvas, { clientX: 80, clientY: 60, pointerId: 1 });
      expect(onJumpToWorld).toHaveBeenCalledTimes(2);
    } finally {
      getContextSpy.mockRestore();
    }
  });
});
