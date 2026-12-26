import { Badge, Group, Text } from '@mantine/core';
import { Handle, type Node, type NodeProps, Position } from '@xyflow/react';
import { ChevronDown, ChevronUp, KeyRound, Link2, Star } from 'lucide-react';
import { createContext, memo, useContext } from 'react';
import { formatSqlTableName } from '../../types';
import { formatSqlType } from '../../utils/sqlTypeFormat';
import { DEFAULT_VISIBLE_COLS, type TableNodeData } from './erLayoutAndExport';

export type { TableNodeData } from './erLayoutAndExport';

export type ErZoomTier = 'macro' | 'keys' | 'full';

export const ErZoomTierContext = createContext<ErZoomTier>('full');

export const ErTableNode = memo(function ErTableNode({ id, data }: NodeProps<Node<TableNodeData>>) {
  const {
    table,
    dsColor,
    isMultiDs,
    rowsLabel,
    mode,
    isSelected,
    dimmed,
    direction,
    pkSet,
    fkSet,
    connectedColSet,
    highlightedColSet,
    ruleChips,
    showRulesOverlay,
    expanded,
    canEdit,
    cardHeight,
    isStarHub,
    starHubRefCount,
    hubWiresExpanded,
    onToggleHubWires,
    portalStubsByCol,
    hiddenPortalStubCount,
    onPortalJump,
    onToggleExpand,
    onColumnClick,
  } = data;

  const zoomTier = useContext(ErZoomTierContext);
  const visibleCols = expanded ? table.columns : table.columns.slice(0, DEFAULT_VISIBLE_COLS);
  const hiddenCount = Math.max(0, table.columns.length - DEFAULT_VISIBLE_COLS);
  const canToggle = table.columns.length > DEFAULT_VISIBLE_COLS;
  const totalStubs =
    (portalStubsByCol ? Array.from(portalStubsByCol.values()).reduce((acc, a) => acc + a.length, 0) : 0) +
    (hiddenPortalStubCount ?? 0);

  const nodeStyle = {
    borderColor: isSelected
      ? `var(--mantine-color-${dsColor}-6)`
      : isStarHub
        ? 'var(--mantine-color-orange-5)'
        : undefined,
    boxShadow: isSelected ? `0 0 0 2px var(--mantine-color-${dsColor}-2), var(--sdg-shadow-md)` : undefined,
    minHeight: cardHeight,
  };

  if (zoomTier === 'macro') {
    return (
      <div
        className={`sdg-er-node sdg-er-node--macro${dimmed ? ' sdg-er-node--dimmed' : ''}`}
        data-node-id={id}
        style={nodeStyle}
      >
        <div
          className="sdg-er-node-header sdg-er-node-header--macro"
          style={{
            background: `var(--mantine-color-${dsColor}-light)`,
            borderBottom: `1px solid var(--mantine-color-${dsColor}-light-hover)`,
            height: '100%',
            minHeight: cardHeight,
          }}
        >
          <div className="sdg-er-macro-meta">
            {isStarHub ? (
              <span className="sdg-er-hub-badge">★ Hub · {starHubRefCount} refs</span>
            ) : (
              <span>{table.id.schema ?? table.id.dataSource ?? ''}</span>
            )}
            <span>{rowsLabel}</span>
          </div>
          <div className="sdg-er-macro-title" title={formatSqlTableName(table.id)}>
            {table.id.name}
          </div>
          <div className="sdg-er-macro-pills">
            <span>{table.columns.length} cols</span>
            {table.foreignKeys.length > 0 && <span>{table.foreignKeys.length} FK</span>}
            {ruleChips.length > 0 && <span>{ruleChips.length} rules</span>}
            {totalStubs > 0 && <span>← {totalStubs} hub</span>}
          </div>
        </div>
      </div>
    );
  }

  const keyOnlyRows =
    zoomTier === 'keys'
      ? visibleCols.filter((c) => {
          const upper = c.name.toUpperCase();
          return pkSet.has(upper) || fkSet.has(upper) || connectedColSet.has(upper);
        })
      : visibleCols;
  const hiddenNonKeyCount = zoomTier === 'keys' ? Math.max(0, table.columns.length - keyOnlyRows.length) : 0;

  return (
    <div className={`sdg-er-node${dimmed ? ' sdg-er-node--dimmed' : ''}`} data-node-id={id} style={nodeStyle}>
      {direction === 'TD' && (
        <Handle
          id="tbl:T"
          type="source"
          position={Position.Top}
          className="sdg-col-handle sdg-col-handle--active"
          title={`Drag to link ${table.id.name}`}
        />
      )}

      {/* Clean table header with subtle datasource indicator */}
      <div
        className="sdg-er-node-header"
        style={{
          padding: '7px 12px',
          background: `var(--mantine-color-${dsColor}-light)`,
          borderBottom: `1px solid var(--mantine-color-${dsColor}-light-hover)`,
        }}
      >
        <Handle
          id="tbl:L"
          type="source"
          position={Position.Left}
          className="sdg-col-handle sdg-col-handle--active"
          title={`Drag to link ${table.id.name}`}
        />
        <Group justify="space-between" wrap="nowrap" gap={6} mb={2}>
          <Group gap={5} wrap="nowrap" style={{ minWidth: 0 }}>
            {isMultiDs && table.id.dataSource && (
              <Badge size="xs" color={dsColor} variant="filled" style={{ flexShrink: 0 }}>
                {table.id.dataSource}
              </Badge>
            )}
            {isStarHub ? (
              <Badge
                size="xs"
                color="orange"
                variant="light"
                leftSection={<Star size={9} aria-hidden="true" />}
                style={{ flexShrink: 0 }}
              >
                Hub · {starHubRefCount}
              </Badge>
            ) : (
              table.id.schema && (
                <Text size="xs" c="dimmed" truncate>
                  {table.id.schema}
                </Text>
              )
            )}
          </Group>
          <Group gap={4} wrap="nowrap" style={{ flexShrink: 0 }}>
            {isStarHub && onToggleHubWires && (
              <button
                type="button"
                className="sdg-er-hub-wire-btn nodrag nopan"
                onClick={(e) => {
                  e.stopPropagation();
                  onToggleHubWires(id);
                }}
                title={hubWiresExpanded ? 'Hide global hub wires' : `Show all ${starHubRefCount ?? ''} incoming wires`}
              >
                {hubWiresExpanded ? 'Hide wires' : 'Wires'}
              </button>
            )}
            <Badge
              size="xs"
              color={mode === 'SKIP' ? 'gray' : dsColor}
              variant="default"
              style={{
                flexShrink: 0,
                background: 'var(--sdg-surface-bg)',
                borderColor: 'var(--sdg-border)',
              }}
            >
              {rowsLabel}
            </Badge>
          </Group>
        </Group>
        <Text fw={700} size="sm" truncate title={formatSqlTableName(table.id)}>
          {table.id.name}
        </Text>
        <Handle
          id="tbl:R"
          type="source"
          position={Position.Right}
          className="sdg-col-handle sdg-col-handle--active"
          title={`Drag to link ${table.id.name}`}
        />
      </div>

      {/* Optional Business Rules Overlay strip */}
      {showRulesOverlay && ruleChips.length > 0 && (
        <div className="sdg-er-rules-strip">
          {ruleChips.slice(0, 3).map((chip) => (
            <Badge key={chip} size="xs" variant="default" color="gray" fz="10px" px={5}>
              {chip}
            </Badge>
          ))}
          {ruleChips.length > 3 && (
            <Badge size="xs" variant="light" color="indigo" fz="10px" px={5}>
              +{ruleChips.length - 3}
            </Badge>
          )}
        </div>
      )}

      {/* Column list with per-column handles, Star-Hub portal stubs, and click-to-edit */}
      <div>
        {keyOnlyRows.map((col) => {
          const upper = col.name.toUpperCase();
          const isPk = pkSet.has(upper);
          const isFk = fkSet.has(upper);
          const isConnected = connectedColSet.has(upper);
          const isHighlighted = highlightedColSet.has(upper);
          const stubs = portalStubsByCol?.get(upper);
          const editableCol = canEdit && !col.systemManaged && !isFk && zoomTier === 'full';
          const handleCls = `sdg-col-handle${isHighlighted || isConnected || isPk || isFk ? ' sdg-col-handle--active' : ''}`;
          const rowCls = `sdg-er-node-row sdg-er-node-row--col${isHighlighted ? ' sdg-er-node-row--highlighted' : ''}${editableCol ? ' sdg-er-node-row--clickable nodrag' : ''}`;
          const colContent = (
            <>
              <Group gap={5} wrap="nowrap" style={{ minWidth: 0 }}>
                {isPk ? (
                  <KeyRound size={11} color="var(--mantine-color-orange-6)" style={{ flexShrink: 0 }} />
                ) : isFk ? (
                  <Link2 size={11} color="var(--mantine-color-indigo-5)" style={{ flexShrink: 0 }} />
                ) : (
                  <span style={{ width: 11, flexShrink: 0 }} />
                )}
                <Text size="xs" fw={isHighlighted || isPk || isFk ? 600 : 400} truncate>
                  {col.name}
                </Text>
              </Group>
              {stubs && stubs.length > 0 ? (
                <button
                  type="button"
                  className="sdg-er-portal-pill nodrag nopan"
                  title={`Jump to Star Hub ${stubs[0].hubShortLabel}`}
                  onClick={(e) => {
                    e.stopPropagation();
                    onPortalJump?.(id, stubs[0].hubTableId);
                  }}
                >
                  ← {stubs[0].hubShortLabel}
                </button>
              ) : (
                <Text size="xs" c="dimmed" ff="monospace" style={{ flexShrink: 0, fontSize: 10.5 }}>
                  {formatSqlType(col, { lowercase: true })}
                </Text>
              )}
            </>
          );
          return (
            <div
              key={col.name}
              className={rowCls}
              title={
                editableCol
                  ? `Click to edit rule for ${table.id.name}.${col.name}`
                  : `${table.id.name}.${col.name} (${formatSqlType(col, { lowercase: true })})`
              }
            >
              {zoomTier === 'full' && (
                <Handle
                  id={`col:${col.name}:L`}
                  type="source"
                  position={Position.Left}
                  className={handleCls}
                  title={`Drag from ${table.id.name}.${col.name} to link`}
                />
              )}
              {editableCol ? (
                <button
                  type="button"
                  onClick={(e) => {
                    e.stopPropagation();
                    onColumnClick(id, col.name);
                  }}
                  style={{
                    flex: 1,
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 8,
                    minWidth: 0,
                    background: 'transparent',
                    border: 0,
                    padding: 0,
                    color: 'inherit',
                    font: 'inherit',
                    textAlign: 'left',
                    cursor: 'pointer',
                  }}
                >
                  {colContent}
                </button>
              ) : (
                colContent
              )}
              {zoomTier === 'full' && (
                <Handle
                  id={`col:${col.name}:R`}
                  type="source"
                  position={Position.Right}
                  className={handleCls}
                  title={`Drag from ${table.id.name}.${col.name} to link`}
                />
              )}
            </div>
          );
        })}
        {zoomTier === 'keys' && hiddenNonKeyCount > 0 && (
          <div className="sdg-er-node-row sdg-er-node-row--expand" style={{ fontSize: 11, opacity: 0.72 }}>
            +{hiddenNonKeyCount} non-key column{hiddenNonKeyCount === 1 ? '' : 's'} (zoom in to edit)
          </div>
        )}
        {zoomTier === 'full' && canToggle && (
          <button
            type="button"
            className="sdg-er-node-row sdg-er-node-row--expand nodrag nopan"
            style={{ width: '100%', border: 0, borderTop: '1px solid var(--sdg-border)', font: 'inherit' }}
            onClick={(e) => {
              e.stopPropagation();
              onToggleExpand(id);
            }}
            title={expanded ? 'Collapse extra columns' : 'Expand all columns to inspect or link directly'}
          >
            <Group gap={4} wrap="nowrap">
              {expanded ? <ChevronUp size={12} /> : <ChevronDown size={12} />}
              <Text size="xs" c="dimmed" fw={500}>
                {expanded
                  ? 'Show fewer columns'
                  : `+${hiddenCount} more column${hiddenCount === 1 ? '' : 's'} · expand`}
                {!expanded && (hiddenPortalStubCount ?? 0) > 0 ? ` · ${hiddenPortalStubCount} hub ref` : ''}
              </Text>
            </Group>
          </button>
        )}
      </div>

      {direction === 'TD' && (
        <Handle
          id="tbl:B"
          type="source"
          position={Position.Bottom}
          className="sdg-col-handle sdg-col-handle--active"
          title={`Drag to link ${table.id.name}`}
        />
      )}
    </div>
  );
});
