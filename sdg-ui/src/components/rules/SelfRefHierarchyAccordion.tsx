import { Badge, Button, Card, Code, Group, NumberInput, SimpleGrid, Stack, Text } from '@mantine/core';
import { GitBranch, Trash2 } from 'lucide-react';
import type { SelfRefHierarchyConfig, TableConfig } from '../../types';
import { RuleSectionFrame, type UndoDeleteNotifier } from './ruleAccordionShared';

interface SelfRefHierarchyAccordionProps {
  frameless?: boolean;
  selfRef?: SelfRefHierarchyConfig;
  canEdit: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function SelfRefHierarchyAccordion({
  frameless,
  selfRef,
  canEdit,
  onUpdateTableConfig,
  onShowUndoDelete,
}: SelfRefHierarchyAccordionProps) {
  return (
    <RuleSectionFrame
      frameless={frameless}
      value="hierarchy"
      icon={<GitBranch size={16} />}
      ruleId="hierarchy"
      badge={
        selfRef != null ? (
          <Badge size="xs" color="indigo">
            Max ≤ {selfRef.maxDepth ?? 5}
          </Badge>
        ) : undefined
      }
    >
      <Card withBorder p="xs" radius="sm">
        <Stack gap="xs">
          <Group justify="space-between">
            <Text size="xs" c="dimmed">
              Guarantees an acyclic hierarchy tree for self-referencing foreign keys whose depth never exceeds{' '}
              <Code>Max Tree Depth</Code>.
            </Text>
            {canEdit && selfRef != null && (
              <Button
                size="compact-xs"
                variant="light"
                color="red"
                leftSection={<Trash2 size={11} />}
                onClick={() => {
                  const prev = selfRef;
                  onUpdateTableConfig({ selfRefHierarchy: undefined });
                  onShowUndoDelete('Removed Self-Referencing Tree Depth Limit', { selfRefHierarchy: prev });
                }}
              >
                Remove Limit
              </Button>
            )}
          </Group>
          <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
            <NumberInput
              size="xs"
              label="Max Tree Depth"
              min={1}
              max={50}
              disabled={!canEdit}
              value={selfRef?.maxDepth ?? 5}
              onChange={(v) =>
                onUpdateTableConfig({
                  selfRefHierarchy: { maxDepth: Number(v) || 5, rootRate: selfRef?.rootRate ?? 0.1 },
                })
              }
            />
            <NumberInput
              size="xs"
              label="Top-Level Root Chance (%)"
              min={0}
              max={100}
              step={5}
              suffix="%"
              disabled={!canEdit}
              value={Math.round((selfRef?.rootRate ?? 0.1) * 100)}
              onChange={(v) =>
                onUpdateTableConfig({
                  selfRefHierarchy: {
                    maxDepth: selfRef?.maxDepth ?? 5,
                    rootRate: Math.min(1, Math.max(0, (Number(v) || 10) / 100)),
                  },
                })
              }
            />
          </SimpleGrid>
        </Stack>
      </Card>
    </RuleSectionFrame>
  );
}
