import { Badge, Group, Paper, Select, SimpleGrid, Stack, Switch, Text, TextInput } from '@mantine/core';
import { History } from 'lucide-react';
import type { CopyMaskResumeFields, SubsetExecutionMode } from '../../types';
import { DEFAULT_COPY_MASK_RESUME_OPTIONS } from './copyMaskPayloadHelper';

export interface CopyMaskResumeOptionsProps {
  value: CopyMaskResumeFields;
  onChange: (next: CopyMaskResumeFields) => void;
}

const EXECUTION_MODE_OPTIONS: { value: SubsetExecutionMode; label: string }[] = [
  { value: 'AUTO', label: 'AUTO (Temp Table + Standby Fallback)' },
  { value: 'TEMP_TABLE', label: 'TEMP_TABLE (DB Semi-Joins)' },
  { value: 'OUT_OF_CORE', label: 'OUT_OF_CORE (Keyset + Roaring64Bitmap)' },
];

export function CopyMaskResumeOptions({ value, onChange }: CopyMaskResumeOptionsProps) {
  const effective: CopyMaskResumeFields = { ...DEFAULT_COPY_MASK_RESUME_OPTIONS, ...value };

  function patch(partial: Partial<CopyMaskResumeFields>) {
    onChange({ ...effective, ...partial });
  }

  return (
    <Paper
      withBorder
      p="md"
      radius="md"
      component="section"
      aria-label="Out-of-core execution, resume, and delta options"
    >
      <Stack gap="sm">
        <Group justify="space-between" align="center" wrap="wrap" gap="xs">
          <Group gap={6} wrap="nowrap">
            <History size={15} opacity={0.75} aria-hidden="true" />
            <Text size="sm" fw={700}>
              Subsetting Engine, Resume &amp; Delta Watermark
            </Text>
          </Group>
          <Group gap={6} wrap="wrap">
            <Badge size="xs" variant="light" color="indigo">
              {effective.executionMode ?? 'AUTO'}
            </Badge>
            {effective.resume && (
              <Badge size="xs" variant="light" color="teal">
                Resume Armed
              </Badge>
            )}
            {effective.incrementalColumn?.trim() && (
              <Badge size="xs" variant="filled" color="indigo">
                Delta: {effective.incrementalColumn.trim()}
              </Badge>
            )}
          </Group>
        </Group>

        <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="sm">
          <Select
            size="xs"
            label="Execution Mode"
            description="Subsetting engine strategy"
            data={EXECUTION_MODE_OPTIONS}
            value={effective.executionMode ?? 'AUTO'}
            onChange={(v) => patch({ executionMode: (v as SubsetExecutionMode) ?? 'AUTO' })}
          />
          <TextInput
            size="xs"
            label="Incremental Watermark Column"
            description="Optional monotonic column (e.g. updated_at)"
            placeholder="e.g. updated_at"
            value={effective.incrementalColumn ?? ''}
            onChange={(e) => patch({ incrementalColumn: e.currentTarget.value })}
          />
          <TextInput
            size="xs"
            label="Since"
            description="Watermark lower bound or AUTO"
            placeholder="AUTO or 2026-01-01T00:00:00Z"
            disabled={!effective.incrementalColumn?.trim()}
            value={effective.since ?? ''}
            onChange={(e) => patch({ since: e.currentTarget.value })}
          />
        </SimpleGrid>

        <Group gap="lg" align="flex-end" wrap="wrap">
          <Switch
            size="xs"
            color="indigo"
            label="Resume from Failed Run"
            checked={Boolean(effective.resume)}
            onChange={(e) => patch({ resume: e.currentTarget.checked })}
          />
          <TextInput
            size="xs"
            w={260}
            label="Resume Run ID"
            placeholder="mask-..."
            disabled={!effective.resume}
            value={effective.resumeRunId ?? ''}
            onChange={(e) => patch({ resumeRunId: e.currentTarget.value })}
          />
          <Switch
            size="xs"
            color="orange"
            label="Require Approval Gate"
            checked={Boolean(effective.requireApproval)}
            onChange={(e) => patch({ requireApproval: e.currentTarget.checked })}
          />
          {effective.requireApproval && (
            <TextInput
              size="xs"
              w={260}
              label="Approval Reason"
              placeholder="e.g. Production PII migration"
              value={effective.approvalReason ?? ''}
              onChange={(e) => patch({ approvalReason: e.currentTarget.value })}
            />
          )}
        </Group>
      </Stack>
    </Paper>
  );
}
