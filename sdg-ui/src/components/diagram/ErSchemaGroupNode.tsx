import { Handle, type Node, type NodeProps, Position } from '@xyflow/react';
import { Maximize2, Minus, Plus } from 'lucide-react';
import { memo } from 'react';
import type { SchemaGroupNodeData } from './erGraphMetrics';

export const ErSchemaGroupNode = memo(function ErSchemaGroupNode({ data }: NodeProps<Node<SchemaGroupNodeData>>) {
  const {
    groupKey,
    label,
    subtitle,
    accentColor,
    tableCount,
    externalFkCount,
    collapsed,
    isStandaloneTray,
    isHubLane,
    frameWidth,
    frameHeight,
    onToggleGroup,
    onFitGroup,
  } = data;

  const accentVar = `var(--mantine-color-${accentColor}-6)`;

  if (collapsed) {
    return (
      <div
        className="sdg-er-schema-super nodrag"
        data-group-key={groupKey}
        style={{
          width: frameWidth,
          height: frameHeight,
          borderColor: `var(--mantine-color-${accentColor}-5)`,
        }}
      >
        <Handle id="tbl:L" type="target" position={Position.Left} className="sdg-col-handle sdg-col-handle--active" />
        <div className="sdg-er-schema-super-head">
          <span className="sdg-er-schema-dot" style={{ background: accentVar }} aria-hidden="true" />
          <span className="sdg-er-schema-title">{label}</span>
          <button
            type="button"
            className="sdg-er-frame-btn nodrag nopan"
            aria-label={`Expand ${label} schema group`}
            onClick={(e) => {
              e.stopPropagation();
              onToggleGroup(groupKey);
            }}
          >
            <Plus size={12} aria-hidden="true" />
            <span>Expand</span>
          </button>
        </div>
        <div className="sdg-er-schema-super-meta">
          <span>
            {tableCount} table{tableCount === 1 ? '' : 's'}
          </span>
          {externalFkCount > 0 && (
            <span>
              {' '}
              · {externalFkCount} cross-group FK{externalFkCount === 1 ? '' : 's'}
            </span>
          )}
        </div>
        <Handle id="tbl:R" type="source" position={Position.Right} className="sdg-col-handle sdg-col-handle--active" />
      </div>
    );
  }

  return (
    <div
      className={`sdg-er-schema-frame${isStandaloneTray ? ' sdg-er-schema-frame--tray' : ''}${isHubLane ? ' sdg-er-schema-frame--hub' : ''}`}
      data-group-key={groupKey}
      style={{
        width: frameWidth,
        height: frameHeight,
        pointerEvents: 'none',
      }}
    >
      <div className="sdg-er-schema-frame-head" style={{ pointerEvents: 'auto' }}>
        <div className="sdg-er-schema-frame-left">
          <span className="sdg-er-schema-dot" style={{ background: accentVar }} aria-hidden="true" />
          <span className="sdg-er-schema-title">{label}</span>
          <span className="sdg-er-schema-count">{tableCount}</span>
          {subtitle && <span className="sdg-er-schema-sub">{subtitle}</span>}
        </div>
        <div className="sdg-er-schema-frame-actions">
          <button
            type="button"
            className="sdg-er-frame-btn nodrag nopan"
            title={`Fit ${label} in viewport`}
            aria-label={`Fit ${label} group`}
            onClick={(e) => {
              e.stopPropagation();
              onFitGroup(groupKey);
            }}
          >
            <Maximize2 size={11} aria-hidden="true" />
          </button>
          <button
            type="button"
            className="sdg-er-frame-btn nodrag nopan"
            title={`Collapse ${label} into a super-node`}
            aria-label={`Collapse ${label} group`}
            onClick={(e) => {
              e.stopPropagation();
              onToggleGroup(groupKey);
            }}
          >
            <Minus size={12} aria-hidden="true" />
            <span>Collapse</span>
          </button>
        </div>
      </div>
    </div>
  );
});
