import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { type ReactNode, useState } from 'react';
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { AuthzProvider } from '../auth/AuthzContext';
import type { ProjectConfig, SchemaResponse, TableDef } from '../types';

const fitViewMock = vi.fn();
const setCenterMock = vi.fn();
let latestMockNodes: Array<{
  id: string;
  type?: string;
  position: { x: number; y: number };
  data: Record<string, unknown>;
}> = [];
let latestMockEdges: Array<{ id: string; source: string; target: string; data?: Record<string, unknown> }> = [];

vi.mock('@xyflow/react', () => {
  return {
    ConnectionMode: { Loose: 'loose' },
    MarkerType: { ArrowClosed: 'arrowclosed' },
    Position: { Top: 'top', Bottom: 'bottom', Left: 'left', Right: 'right' },
    ReactFlowProvider: ({ children }: { children: ReactNode }) => <>{children}</>,
    Background: () => <div data-testid="rf-bg" />,
    Controls: () => <div data-testid="rf-controls" />,
    MiniMap: () => <div data-testid="rf-minimap" />,
    Handle: ({ id }: { id: string }) => <span data-testid={`handle-${id}`} />,
    useUpdateNodeInternals: () => vi.fn(),
    useNodesState: <T,>(init: T[]) => {
      const [nodes, setNodes] = useState<T[]>(init);
      return [nodes, setNodes, vi.fn()] as const;
    },
    useEdgesState: <T,>(init: T[]) => {
      const [edges, setEdges] = useState<T[]>(init);
      return [edges, setEdges, vi.fn()] as const;
    },
    useReactFlow: () => ({
      fitView: fitViewMock,
      fitBounds: fitViewMock,
      setCenter: setCenterMock,
      screenToFlowPosition: (p: { x: number; y: number }) => p,
      getNode: (id: string) => latestMockNodes.find((n) => n.id === id),
      getNodes: () => latestMockNodes,
    }),
    ReactFlow: ({
      nodes,
      edges,
      nodeTypes,
      onNodeClick,
      onNodeMouseEnter,
      onNodeMouseLeave,
      onEdgeClick,
      onEdgeMouseEnter,
      onEdgeMouseLeave,
      onConnect,
      children,
    }: {
      nodes: typeof latestMockNodes;
      edges: typeof latestMockEdges;
      nodeTypes: Record<string, React.ComponentType<{ id: string; data: Record<string, unknown> }>>;
      onNodeClick?: (e: unknown, n: (typeof latestMockNodes)[number]) => void;
      onNodeMouseEnter?: (e: unknown, n: (typeof latestMockNodes)[number]) => void;
      onNodeMouseLeave?: () => void;
      onEdgeClick?: (e: unknown, ed: (typeof latestMockEdges)[number]) => void;
      onEdgeMouseEnter?: (e: unknown, ed: (typeof latestMockEdges)[number]) => void;
      onEdgeMouseLeave?: () => void;
      onConnect?: (conn: { source: string; target: string; sourceHandle?: string; targetHandle?: string }) => void;
      children?: ReactNode;
    }) => {
      latestMockNodes = nodes;
      latestMockEdges = edges;
      return (
        <div data-testid="rf-canvas">
          {nodes.map((n) => {
            const NodeComp = nodeTypes[n.type ?? 'dbTable'] ?? nodeTypes.dbTable;
            return (
              // biome-ignore lint/a11y/noStaticElementInteractions: ReactFlow test mock wrapper containing nested TableNode buttons
              <div
                key={n.id}
                data-testid={`node-${n.id}`}
                onClick={() => onNodeClick?.({}, n)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter') onNodeClick?.({}, n);
                }}
                onMouseEnter={() => onNodeMouseEnter?.({}, n)}
                onMouseLeave={() => onNodeMouseLeave?.()}
              >
                <NodeComp id={n.id} data={n.data} />
              </div>
            );
          })}
          {edges.map((ed) => (
            <button
              key={ed.id}
              type="button"
              data-testid={`edge-${ed.id}`}
              onClick={() => onEdgeClick?.({}, ed)}
              onMouseEnter={() => onEdgeMouseEnter?.({}, ed)}
              onMouseLeave={() => onEdgeMouseLeave?.()}
            >
              {ed.id}
            </button>
          ))}
          {onConnect && (
            <button
              type="button"
              data-testid="trigger-connect"
              onClick={() =>
                onConnect({
                  source: 'pg::CORE.ORDERS',
                  target: 'pg::CORE.CUSTOMERS',
                  sourceHandle: 'col:CUSTOMER_ID:L',
                  targetHandle: 'col:CUSTOMER_ID:R',
                })
              }
            >
              Connect
            </button>
          )}
          {children}
        </div>
      );
    },
  };
});

import { ErDiagram } from '../components/ErDiagram';

function makeCol(name: string, logicalType = 'VARCHAR', nullable = false) {
  return {
    name,
    rawSqlType: logicalType,
    logicalType,
    length: logicalType === 'VARCHAR' ? 40 : null,
    precision: null,
    scale: null,
    nullable,
    defaultExpression: null,
    identity: false,
    computed: false,
    temporal: false,
  };
}

const CUSTOMERS: TableDef = {
  id: { dataSource: 'pg', schema: 'CORE', name: 'CUSTOMERS' },
  columns: [
    makeCol('CUSTOMER_ID', 'BIGINT'),
    makeCol('EMAIL', 'VARCHAR'),
    ...Array.from({ length: 10 }, (_, i) => makeCol(`EXTRA_${i}`, 'VARCHAR', true)),
  ],
  primaryKeyColumns: ['CUSTOMER_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const ORDERS: TableDef = {
  id: { dataSource: 'pg', schema: 'CORE', name: 'ORDERS' },
  columns: [makeCol('ORDER_ID', 'BIGINT'), makeCol('CUSTOMER_ID', 'BIGINT'), makeCol('TOTAL', 'DECIMAL')],
  primaryKeyColumns: ['ORDER_ID'],
  foreignKeys: [
    {
      name: 'FK_ORD_CUST',
      sourceTable: { dataSource: 'pg', schema: 'CORE', name: 'ORDERS' },
      sourceColumns: ['CUSTOMER_ID'],
      targetTable: { dataSource: 'pg', schema: 'CORE', name: 'CUSTOMERS' },
      targetColumns: ['CUSTOMER_ID'],
      logical: false,
    },
  ],
  checkConstraints: [],
};

const SCHEMA: SchemaResponse = {
  workspace: 'shop',
  dialect: 'POSTGRESQL',
  dataSources: [
    { id: 'pg', name: 'Core PG', dialect: 'POSTGRESQL', ddlFiles: [] },
    { id: 'ora', name: 'Billing Ora', dialect: 'ORACLE', ddlFiles: [] },
  ],
  tables: [CUSTOMERS, ORDERS],
  plan: {
    insertOrder: [
      { table: CUSTOMERS, mode: 'GENERATE', targetRows: 50 },
      { table: ORDERS, mode: 'GENERATE', targetRows: 150 },
    ],
    deleteOrder: [],
    deferredCycleUpdates: [],
  },
  validationIssues: [],
  diff: null,
};

const CONFIG: ProjectConfig = {
  name: 'shop',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: [],
  projectTables: ['pg::CORE.ORDERS'],
  tables: {
    'pg::CORE.ORDERS': {
      mode: 'GENERATE',
      columns: {},
      rowInvariants: [{ expression: "#row['TOTAL'] > 0" }],
      siblingSplits: [{ column: 'TOTAL' }],
      exclusiveGroups: [{ columns: ['ORDER_ID', 'TOTAL'] }],
      logicalUniqueKeys: [{ columns: ['ORDER_ID'] }],
    },
  },
};

describe('ErDiagram', () => {
  const origPath2D = globalThis.Path2D;
  beforeAll(() => {
    if (typeof globalThis.Path2D === 'undefined') {
      vi.stubGlobal(
        'Path2D',
        class {
          moveTo() {}
          lineTo() {}
          bezierCurveTo() {}
          closePath() {}
        }
      );
    }
  });
  afterAll(() => {
    if (origPath2D === undefined) {
      vi.unstubAllGlobals();
    }
  });
  afterEach(() => {
    vi.restoreAllMocks();
    fitViewMock.mockClear();
    setCenterMock.mockClear();
  });

  it('renders nodes, toolbar controls, expands columns, inspects table & relationship drawers, and links tables via drag-to-connect', async () => {
    const addMapSpy = vi.spyOn(api, 'addMapping').mockResolvedValue(SCHEMA);
    const createUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:svg');
    const revokeUrl = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});

    const onSelectTable = vi.fn();
    const onMappingCreated = vi.fn().mockResolvedValue(undefined);
    const onOpenScopeModal = vi.fn();

    const adminRole = 'PROJECT_ADMIN' as const;
    render(
      <AuthzProvider
        role={adminRole}
        openMode={false}
        projectPermissions={['PROJECT_READ', 'PROJECT_EDIT', 'SCHEMA_EDIT']}
        globalPermissions={[]}
      >
        <MantineProvider env="test">
          <ErDiagram
            workspace="shop"
            schema={SCHEMA}
            config={CONFIG}
            selectedTable="pg::CORE.ORDERS"
            canEdit
            onSelectTable={onSelectTable}
            onMappingCreated={onMappingCreated}
            onOpenScopeModal={onOpenScopeModal}
          />
        </MantineProvider>
      </AuthzProvider>
    );

    // Toolbar interactions: scope filter, Edit Scope, Rules overlay, FK Labels, Direction TD, SVG export, Reset
    fireEvent.click(screen.getByRole('button', { name: 'Edit Scope' }));
    expect(onOpenScopeModal).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole('button', { name: 'Rules' }));
    fireEvent.click(screen.getByRole('button', { name: 'FK Labels' }));
    fireEvent.click(screen.getByText('Vertical'));
    fireEvent.click(screen.getByRole('button', { name: 'SVG' }));
    expect(createUrl).toHaveBeenCalledTimes(1);
    expect(clickSpy).toHaveBeenCalledTimes(1);
    expect(revokeUrl).toHaveBeenCalledWith('blob:svg');
    fireEvent.click(screen.getByRole('button', { name: 'Reset' }));

    // Focus table dropdown
    fireEvent.click(screen.getByPlaceholderText('Focus table...'));
    fireEvent.click(screen.getByRole('option', { name: /CUSTOMERS/i }));
    expect(setCenterMock).toHaveBeenCalled();

    // Expand extra columns on CUSTOMERS card & click EMAIL column directly
    const custNode = screen.getByTestId('node-pg::CORE.CUSTOMERS');
    fireEvent.click(within(custNode).getByRole('button', { name: /\+2 more columns/i }));
    expect(within(custNode).getByRole('button', { name: 'Show fewer columns' })).toBeVisible();
    fireEvent.click(within(custNode).getByRole('button', { name: /EMAIL/i }));
    expect(onSelectTable).toHaveBeenCalledWith('pg::CORE.CUSTOMERS', undefined, 'EMAIL');

    // Hover and click node -> opens ErTableInspectorDrawer
    fireEvent.mouseEnter(custNode);
    fireEvent.mouseLeave(custNode);
    fireEvent.click(custNode);
    expect(await screen.findByRole('button', { name: /Edit Table & Column Rules/i })).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Edit Table & Column Rules/i }));
    expect(onSelectTable).toHaveBeenCalledWith('pg::CORE.CUSTOMERS');

    // Hover and click edge -> shows HUD and opens ErRelationshipInspectorDrawer
    const edgeBtn = screen.getByTestId('edge-pg::CORE.ORDERS->pg::CORE.CUSTOMERS:FK_ORD_CUST');
    fireEvent.mouseEnter(edgeBtn);
    expect(screen.getByText('SQL FK')).toBeVisible();
    fireEvent.click(edgeBtn);
    expect(await screen.findByText('Relationship Inspector')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Configure Same-Owner Tenant Scope/i }));
    expect(onSelectTable).toHaveBeenCalledWith('pg::CORE.ORDERS', 'scoped-fk');
    fireEvent.mouseLeave(edgeBtn);

    // Drag-to-connect modal -> swap direction and save mapping
    fireEvent.click(screen.getByTestId('trigger-connect'));
    const linkDialog = await screen.findByRole('dialog');
    expect(within(linkDialog).getByText(/Link Tables/i)).toBeVisible();
    fireEvent.click(within(linkDialog).getByRole('button', { name: /Swap Parent/i }));
    fireEvent.click(within(linkDialog).getByRole('button', { name: 'Save Relationship' }));
    await waitFor(() => expect(addMapSpy).toHaveBeenCalledWith('shop', expect.any(Object)));
    expect(onMappingCreated).toHaveBeenCalledTimes(1);
  });

  it('supports Graph | Table view toggle, roving-tabindex keyboard nav with aria-live, and auto-collapse >150 tables', async () => {
    const onSelectTable = vi.fn();
    const adminRole = 'PROJECT_ADMIN' as const;
    render(
      <AuthzProvider
        role={adminRole}
        openMode={false}
        projectPermissions={['PROJECT_READ', 'PROJECT_EDIT', 'SCHEMA_EDIT']}
        globalPermissions={[]}
      >
        <MantineProvider env="test">
          <ErDiagram
            workspace="shop"
            schema={SCHEMA}
            config={{ ...CONFIG, projectTables: [] }}
            selectedTable={null}
            canEdit
            onSelectTable={onSelectTable}
            onMappingCreated={vi.fn().mockResolvedValue(undefined)}
          />
        </MantineProvider>
      </AuthzProvider>
    );

    // Roving-tabindex keyboard navigation on canvas: ArrowDown focuses table, E cycles FK, Enter inspects
    const canvasRegion = screen.getByRole('region', { name: /Entity-Relationship diagram canvas/i });
    fireEvent.keyDown(canvasRegion, { key: 'ArrowDown' });
    expect(screen.getByText(/Focused table CUSTOMERS/i)).toBeInTheDocument();

    fireEvent.keyDown(canvasRegion, { key: 'e' });
    expect(screen.getByText(/Relationship 1 of 1/i)).toBeInTheDocument();

    fireEvent.keyDown(canvasRegion, { key: 'Enter' });
    const inspectorDialog = await screen.findByRole('dialog');
    expect(within(inspectorDialog).getByText('Relationship Inspector')).toBeVisible();
    fireEvent.click(within(inspectorDialog).getByRole('button', { name: /Close/i }));

    // Toggle Graph -> Table view and test Inspect / Tune triggers
    fireEvent.click(screen.getByRole('radio', { name: 'Table' }));
    const relRegion = await screen.findByRole('region', { name: 'Entity-Relationship foreign key relationships' });
    expect(within(relRegion).getByText('pg::CORE.CUSTOMERS')).toBeVisible();
    expect(within(relRegion).getByText('pg::CORE.ORDERS')).toBeVisible();
    fireEvent.click(within(relRegion).getByRole('button', { name: 'Tune' }));
    expect(onSelectTable).toHaveBeenCalledWith('pg::CORE.ORDERS', 'cardinality');

    // Auto-collapse schema super-nodes when visibleTableCount > 150
    const largeTables: TableDef[] = Array.from({ length: 156 }, (_, idx) => {
      const schemaName = idx < 78 ? 'S1' : 'S2';
      const tblName = `T_${idx}`;
      return {
        id: { dataSource: 'pg', schema: schemaName, name: tblName },
        columns: [makeCol('ID', 'BIGINT'), makeCol('REF_ID', 'BIGINT')],
        primaryKeyColumns: ['ID'],
        foreignKeys:
          idx > 0 && idx % 10 !== 0
            ? [
                {
                  name: `FK_${idx}`,
                  sourceTable: { dataSource: 'pg', schema: schemaName, name: tblName },
                  sourceColumns: ['REF_ID'],
                  targetTable: { dataSource: 'pg', schema: schemaName, name: `T_${idx - 1}` },
                  targetColumns: ['ID'],
                  logical: false,
                },
              ]
            : [],
        checkConstraints: [],
      };
    });
    render(
      <AuthzProvider role={adminRole} openMode={false} projectPermissions={['PROJECT_READ']} globalPermissions={[]}>
        <MantineProvider env="test">
          <ErDiagram
            workspace="huge-erp"
            schema={{
              ...SCHEMA,
              workspace: 'huge-erp',
              tables: largeTables,
              plan: { insertOrder: [], deleteOrder: [], deferredCycleUpdates: [] },
            }}
            config={{ ...CONFIG, projectTables: [] }}
            selectedTable={null}
            canEdit={false}
            onSelectTable={vi.fn()}
            onMappingCreated={vi.fn().mockResolvedValue(undefined)}
          />
        </MantineProvider>
      </AuthzProvider>
    );

    expect(await screen.findByRole('button', { name: 'Expand Schemas' })).toBeVisible();
  });
});
