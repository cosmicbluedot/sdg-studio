import { Badge, Button, Group, NumberInput, Select, SimpleGrid, Stack } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Layers } from 'lucide-react';
import { lazy, Suspense, useMemo, useState } from 'react';
import { api } from '../../api';
import { formatTableId, type ShardMode, type ShardPhase, type ShardPlanResponse, type TableDef } from '../../types';
import { StudioDisclosureBand } from '../ui/StudioDisclosureBand';

const ShardPlanPreviewModal = lazy(() => import('./ShardPlanPreviewModal'));

const SHARD_MODE_OPTIONS: { value: ShardMode; label: string }[] = [
  { value: 'COMPONENT', label: 'COMPONENT (Connected Graph)' },
  { value: 'FACT_RANGE', label: 'FACT_RANGE (Fact Tables)' },
  { value: 'ROOT_RANGE', label: 'ROOT_RANGE (Root Entity Slice)' },
];

const SHARD_PHASE_OPTIONS: { value: ShardPhase; label: string }[] = [
  { value: 'ALL', label: 'ALL (Full Run)' },
  { value: 'REPLICATED', label: 'REPLICATED (Lookup Phase)' },
  { value: 'SHARDED', label: 'SHARDED (Worker Phase)' },
];

export interface ShardPlanControlsBandProps {
  workspace: string;
  tables: TableDef[];
}

export function ShardPlanControlsBand({ workspace, tables }: ShardPlanControlsBandProps) {
  const [opened, setOpened] = useState(false);
  const [shardCount, setShardCount] = useState<number>(4);
  const [mode, setMode] = useState<ShardMode>('COMPONENT');
  const [phase, setPhase] = useState<ShardPhase>('ALL');
  const [rootTable, setRootTable] = useState<string | null>(null);
  const [planning, setPlanning] = useState(false);
  const [planResult, setPlanResult] = useState<ShardPlanResponse | null>(null);
  const [modalOpen, setModalOpen] = useState(false);

  const tableOptions = useMemo(() => tables.map((t) => formatTableId(t.id)), [tables]);

  async function handlePreviewPlan() {
    setPlanning(true);
    try {
      const res = await api.planShards(workspace, {
        shardCount: Math.max(1, Math.min(256, shardCount || 4)),
        mode,
        phase,
        rootTable: rootTable?.trim() ? rootTable.trim() : undefined,
      });
      setPlanResult(res);
      setModalOpen(true);
    } catch (err) {
      notifications.show({
        title: 'Shard plan failed',
        message: err instanceof Error ? err.message : String(err),
        color: 'red',
      });
    } finally {
      setPlanning(false);
    }
  }

  return (
    <>
      <StudioDisclosureBand
        title="Horizontal Sharding Plan"
        icon={<Layers size={14} aria-hidden="true" style={{ color: 'var(--mantine-color-dimmed)' }} />}
        opened={opened}
        onToggle={setOpened}
        badge={
          planResult ? (
            <Badge size="xs" variant="light" color="teal" style={{ textTransform: 'none' }}>
              {planResult.shardCount} shards · {planResult.skewRatio.toFixed(2)}x skew
            </Badge>
          ) : undefined
        }
      >
        <Stack gap="sm">
          <SimpleGrid cols={{ base: 1, sm: 2, md: 4 }} spacing="sm">
            <NumberInput
              size="xs"
              label="Shard Count"
              min={1}
              max={256}
              className="sdg-num"
              value={shardCount}
              onChange={(v) => setShardCount(typeof v === 'number' && Number.isFinite(v) ? v : 4)}
            />
            <Select
              size="xs"
              label="Shard Mode"
              data={SHARD_MODE_OPTIONS}
              value={mode}
              allowDeselect={false}
              onChange={(v) => setMode((v as ShardMode) ?? 'COMPONENT')}
            />
            <Select
              size="xs"
              label="Execution Phase"
              data={SHARD_PHASE_OPTIONS}
              value={phase}
              allowDeselect={false}
              onChange={(v) => setPhase((v as ShardPhase) ?? 'ALL')}
            />
            <Select
              size="xs"
              label="Root Table (optional)"
              placeholder="Auto-select root"
              searchable
              clearable
              data={tableOptions}
              value={rootTable}
              onChange={setRootTable}
            />
          </SimpleGrid>

          <Group justify="flex-end" gap="xs">
            <Button
              size="xs"
              variant="light"
              color="indigo"
              leftSection={<Layers size={13} aria-hidden="true" />}
              loading={planning}
              onClick={() => void handlePreviewPlan()}
            >
              Preview Shard Plan
            </Button>
          </Group>
        </Stack>
      </StudioDisclosureBand>

      {modalOpen && (
        <Suspense fallback={null}>
          <ShardPlanPreviewModal opened={modalOpen} plan={planResult} onClose={() => setModalOpen(false)} />
        </Suspense>
      )}
    </>
  );
}
