import { Button, Group, Paper } from '@mantine/core';
import { ArrowLeft, Pin, X } from 'lucide-react';
import type { TableDef } from '../../types';

interface ErSpatialHudBarProps {
  backTrailId: string | null;
  lineageCone: { anchorId: string; hops: 1 | 2 } | null;
  visibleTableIds: Set<string>;
  tableById: Map<string, TableDef>;
  canEdit: boolean;
  onUpdateProjectScope?: (nextProjectTables: string[]) => Promise<void> | void;
  onJumpBack: (prevId: string) => void;
  onSetConeHops: (hops: 1 | 2) => void;
  onClearCone: () => void;
}

export function ErSpatialHudBar({
  backTrailId,
  lineageCone,
  visibleTableIds,
  tableById,
  canEdit,
  onUpdateProjectScope,
  onJumpBack,
  onSetConeHops,
  onClearCone,
}: ErSpatialHudBarProps) {
  if (!backTrailId && !lineageCone) return null;
  return (
    <div className="sdg-er-hud-bar">
      {backTrailId && (
        <Paper withBorder px={6} py={3} radius="md" shadow="xs">
          <Button
            size="compact-xs"
            variant="subtle"
            leftSection={<ArrowLeft size={12} aria-hidden="true" />}
            onClick={() => onJumpBack(backTrailId)}
          >
            Back to {tableById.get(backTrailId)?.id.name ?? backTrailId}
          </Button>
        </Paper>
      )}
      {lineageCone && (
        <Paper withBorder px="xs" py={3} radius="md" shadow="xs">
          <Group gap={6} wrap="nowrap">
            <Button
              size="compact-xs"
              variant={lineageCone.hops === 1 ? 'filled' : 'subtle'}
              color="indigo"
              onClick={() => onSetConeHops(1)}
            >
              ±1 Hop
            </Button>
            <Button
              size="compact-xs"
              variant={lineageCone.hops === 2 ? 'filled' : 'subtle'}
              color="indigo"
              onClick={() => onSetConeHops(2)}
            >
              ±2 Hops
            </Button>
            {canEdit && onUpdateProjectScope && (
              <Button
                size="compact-xs"
                variant="light"
                color="teal"
                leftSection={<Pin size={11} aria-hidden="true" />}
                onClick={() => void onUpdateProjectScope(Array.from(visibleTableIds).sort())}
              >
                Pin Cone ({visibleTableIds.size})
              </Button>
            )}
            <Button
              size="compact-xs"
              variant="subtle"
              color="gray"
              leftSection={<X size={11} aria-hidden="true" />}
              onClick={onClearCone}
            >
              Clear
            </Button>
          </Group>
        </Paper>
      )}
    </div>
  );
}
