import { Badge, Button, Group, Paper, Stack, Text, TextInput, Tooltip } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { AlertTriangle, BookmarkPlus, ExternalLink, GitBranch, ShieldAlert, ShieldCheck, X } from 'lucide-react';
import { useState } from 'react';
import { api } from '../../api';
import type { AssertionPreviewStatus, PreviewViolation } from '../../types';
import { withStableKeys } from '../../utils/listKeys';

export interface PreviewViolationBarProps {
  workspace: string;
  seed: number;
  rowsPerTable: number;
  layout: 'tabs' | 'flow';
  tableNames: string[];
  totalInvariantsChecked: number;
  totalInvariantViolations: number;
  assertions: AssertionPreviewStatus[];
  violations: PreviewViolation[];
  selectedViolation: PreviewViolation | null;
  onSelectViolation: (violation: PreviewViolation | null) => void;
  onFocusTable: (tableName: string) => void;
  onJumpToRule?: (violation: PreviewViolation) => void;
}

function isSameViolation(a: PreviewViolation | null, b: PreviewViolation): boolean {
  if (!a) return false;
  return (
    a.table === b.table && a.rowIndex === b.rowIndex && (a.column ?? '') === (b.column ?? '') && a.ruleId === b.ruleId
  );
}

export function PreviewViolationBar({
  workspace,
  seed,
  rowsPerTable,
  layout,
  tableNames,
  totalInvariantsChecked,
  totalInvariantViolations,
  assertions,
  violations,
  selectedViolation,
  onSelectViolation,
  onFocusTable,
  onJumpToRule,
}: PreviewViolationBarProps) {
  const [saveOpen, setSaveOpen] = useState(false);
  const [scenarioName, setScenarioName] = useState('');
  const [savingScenario, setSavingScenario] = useState(false);

  const hasViolations = totalInvariantViolations > 0 || violations.length > 0;

  function handleSelectFailedAssertion(assertion: AssertionPreviewStatus) {
    const matched = violations.find(
      (v) => v.ruleId === assertion.name || (assertion.table && v.table.toLowerCase() === assertion.table.toLowerCase())
    );
    if (matched) {
      onSelectViolation(matched);
      return;
    }
    const synthetic: PreviewViolation = {
      table: assertion.table ?? tableNames[0] ?? '',
      rowIndex: 0,
      column: assertion.column,
      ruleId: assertion.name,
      ruleKind: 'ASSERTION',
      message: assertion.detail || `Assertion '${assertion.name}' failed`,
    };
    onSelectViolation(synthetic);
  }

  async function handleSaveScenario() {
    const trimmed = scenarioName.trim();
    if (!trimmed) return;
    setSavingScenario(true);
    try {
      const subsetTables = selectedViolation
        ? Array.from(
            new Set([
              selectedViolation.table,
              ...(selectedViolation.fkParentTable ? [selectedViolation.fkParentTable] : []),
            ])
          )
        : tableNames;
      await api.createVendScenario(workspace, {
        displayName: trimmed,
        description: selectedViolation
          ? `Captured from preview violation: ${selectedViolation.ruleId} (${selectedViolation.table})`
          : 'Captured from Live Preview slice',
        subsetTables,
        includeChildren: true,
        rowsPerTable,
        outputFormat: 'JSON',
        seedMode: 'FIXED',
        fixedSeed: seed,
      });
      notifications.show({
        title: 'Vending scenario saved',
        message: `Saved "${trimmed}" with seed ${seed} (${subsetTables.length} table${subsetTables.length === 1 ? '' : 's'}).`,
        color: 'teal',
      });
      setSaveOpen(false);
      setScenarioName('');
    } catch (err) {
      notifications.show({
        title: 'Could not save scenario',
        message: err instanceof Error ? err.message : String(err),
        color: 'red',
      });
    } finally {
      setSavingScenario(false);
    }
  }

  return (
    <Stack gap={6}>
      <Group gap="xs" wrap="wrap">
        {hasViolations ? (
          <Button
            size="compact-xs"
            mih={24}
            color="red"
            variant="light"
            leftSection={<ShieldAlert size={12} aria-hidden="true" />}
            onClick={() => {
              if (violations.length > 0) onSelectViolation(violations[0]);
            }}
          >
            {totalInvariantsChecked} invariant{totalInvariantsChecked === 1 ? '' : 's'} ·{' '}
            {Math.max(totalInvariantViolations, violations.length)} violation
            {Math.max(totalInvariantViolations, violations.length) === 1 ? '' : 's'}
          </Button>
        ) : (
          <Badge size="xs" color="teal" variant="light" leftSection={<ShieldCheck size={11} aria-hidden="true" />}>
            {totalInvariantsChecked} invariant{totalInvariantsChecked === 1 ? '' : 's'} · 0 violations
          </Badge>
        )}

        {layout === 'flow' && tableNames.length > 1 && (
          <Badge size="xs" color="gray" variant="light">
            Topological Parent → Child insert order ({tableNames.length} tables)
          </Badge>
        )}

        {assertions.map((a) =>
          a.passed ? (
            <Tooltip key={`${a.table ?? ''}.${a.name}`} label={a.detail || a.name} multiline maw={260}>
              <Badge size="xs" color="teal" variant="outline">
                ✓ {a.name}
              </Badge>
            </Tooltip>
          ) : (
            <Tooltip key={`${a.table ?? ''}.${a.name}`} label={a.detail || a.name} multiline maw={260}>
              <Button
                size="compact-xs"
                mih={24}
                color="red"
                variant="outline"
                onClick={() => handleSelectFailedAssertion(a)}
              >
                ✗ {a.name}
              </Button>
            </Tooltip>
          )
        )}

        {withStableKeys(violations.slice(0, 8), (v) => `${v.table}-${v.rowIndex}-${v.column ?? 'row'}-${v.ruleId}`).map(
          ({ item: v, key }) => {
            const active = isSameViolation(selectedViolation, v);
            return (
              <Button
                key={key}
                size="compact-xs"
                mih={24}
                color="red"
                variant={active ? 'filled' : 'light'}
                leftSection={<AlertTriangle size={11} aria-hidden="true" />}
                onClick={() => onSelectViolation(v)}
              >
                {v.table} #{v.rowIndex + 1}
                {v.column ? `.${v.column}` : ''}
              </Button>
            );
          }
        )}

        {tableNames.length > 0 && (
          <Button
            size="compact-xs"
            mih={24}
            variant="default"
            leftSection={<BookmarkPlus size={12} aria-hidden="true" />}
            onClick={() => {
              setScenarioName((prev) => prev || `slice-seed-${seed}`);
              setSaveOpen((v) => !v);
            }}
          >
            Save Slice as Vending Scenario
          </Button>
        )}
      </Group>

      {selectedViolation && (
        <Paper
          withBorder
          px="xs"
          py={6}
          radius="sm"
          style={{
            borderColor: 'var(--mantine-color-red-4)',
            background: 'color-mix(in oklab, var(--mantine-color-red-6) 6%, var(--sdg-surface-bg))',
          }}
        >
          <Group justify="space-between" wrap="wrap" gap="xs">
            <Group gap={6} wrap="wrap" style={{ minWidth: 0 }}>
              <Badge size="xs" color="red" variant="filled">
                {selectedViolation.ruleKind}
              </Badge>
              <Text size="xs" fw={600} ff="monospace">
                {selectedViolation.table} row #{selectedViolation.rowIndex + 1}
                {selectedViolation.column ? ` · ${selectedViolation.column}` : ''}
              </Text>
              <Text size="xs" c="dimmed">
                {selectedViolation.message}
              </Text>
              {selectedViolation.fkParentTable && selectedViolation.fkParentRowIndex != null && (
                <Button
                  size="compact-xs"
                  mih={24}
                  variant="light"
                  color="indigo"
                  leftSection={<GitBranch size={11} aria-hidden="true" />}
                  onClick={() => onFocusTable(selectedViolation.fkParentTable!)}
                >
                  Parent FK: {selectedViolation.fkParentTable} #{selectedViolation.fkParentRowIndex + 1}
                </Button>
              )}
            </Group>
            <Group gap={6} wrap="nowrap">
              <Button
                size="compact-xs"
                mih={24}
                variant="light"
                color="indigo"
                leftSection={<ExternalLink size={11} aria-hidden="true" />}
                onClick={() => {
                  if (onJumpToRule) {
                    onJumpToRule(selectedViolation);
                  } else {
                    onFocusTable(selectedViolation.table);
                    notifications.show({
                      title: 'Rule location',
                      message: `Rule "${selectedViolation.ruleId}" on ${selectedViolation.table}${selectedViolation.column ? `.${selectedViolation.column}` : ''}`,
                      color: 'indigo',
                    });
                  }
                }}
              >
                Jump to Rule
              </Button>
              <Button
                size="compact-xs"
                mih={24}
                variant="subtle"
                color="gray"
                aria-label="Clear violation spotlight"
                leftSection={<X size={11} aria-hidden="true" />}
                onClick={() => onSelectViolation(null)}
              >
                Clear
              </Button>
            </Group>
          </Group>
        </Paper>
      )}

      {saveOpen && (
        <Paper withBorder px="xs" py={6} radius="sm">
          <Group gap="xs" wrap="wrap" align="flex-end">
            <TextInput
              size="xs"
              label="Vending scenario name"
              placeholder="failed-order-slice"
              value={scenarioName}
              onChange={(e) => setScenarioName(e.currentTarget.value)}
              style={{ flex: 1, minWidth: 200 }}
            />
            <Button
              size="xs"
              color="indigo"
              loading={savingScenario}
              disabled={!scenarioName.trim()}
              onClick={() => void handleSaveScenario()}
            >
              Save Scenario
            </Button>
            <Button size="xs" variant="subtle" color="gray" onClick={() => setSaveOpen(false)}>
              Cancel
            </Button>
          </Group>
        </Paper>
      )}
    </Stack>
  );
}
