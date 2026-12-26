import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Checkbox,
  Group,
  Loader,
  ScrollArea,
  SegmentedControl,
  Stack,
  Switch,
  Table,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { AlertTriangle, Info, RefreshCw, Search, ShieldAlert, ShieldCheck } from 'lucide-react';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api';
import type { PiiFinding, ProjectConfig, ValidationIssue } from '../../types';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { StudioDrawer } from '../ui';

interface AutoPiiModalProps {
  opened: boolean;
  workspace: string;
  config: ProjectConfig;
  canEdit: boolean;
  mode?: 'all' | 'masking';
  onApplyDraft: (nextConfig: ProjectConfig, issues: ValidationIssue[], summary: string) => void;
  onClose: () => void;
}

function findingKey(f: PiiFinding): string {
  return `${f.table}::${f.column}`;
}

function sensitivityColor(s: string): string {
  if (s === 'HIGH') return 'red';
  if (s === 'MEDIUM') return 'orange';
  return 'gray';
}

function sourceLabel(s: string): string {
  if (s === 'NAME_AND_CONTENT') return 'Name + Content';
  if (s === 'CONTENT') return 'Content';
  return 'Name';
}

export function AutoPiiModal({
  opened,
  workspace,
  config,
  canEdit,
  mode = 'all',
  onApplyDraft,
  onClose,
}: AutoPiiModalProps) {
  const [findings, setFindings] = useState<PiiFinding[]>([]);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [loading, setLoading] = useState(false);
  const [applying, setApplying] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [search, setSearch] = useState('');
  const [tierFilter, setTierFilter] = useState<string>('ALL');
  const [applyGen, setApplyGen] = useState(mode !== 'masking');
  const [applyMask, setApplyMask] = useState(true);
  const [overwrite, setOverwrite] = useState(false);
  const abortRef = useRef<AbortController | null>(null);

  const runScan = useCallback(async () => {
    abortRef.current?.abort();
    const ctrl = new AbortController();
    abortRef.current = ctrl;
    setLoading(true);
    setError(null);
    try {
      const res = await api.scanPii(workspace, ctrl.signal);
      setFindings(res.findings);
      // Pre-select HIGH and MEDIUM findings by default; leave LOW unchecked for explicit opt-in
      setSelected(
        new Set(res.findings.filter((f) => f.sensitivity === 'HIGH' || f.sensitivity === 'MEDIUM').map(findingKey))
      );
    } catch (e) {
      if ((e as Error)?.name !== 'AbortError') setError(String(e));
    } finally {
      setLoading(false);
    }
  }, [workspace]);

  useEffect(() => {
    if (opened && workspace) {
      setApplyGen(mode !== 'masking');
      setApplyMask(true);
      void runScan();
    } else {
      abortRef.current?.abort();
    }
  }, [opened, workspace, mode, runScan]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return findings.filter((f) => {
      if (tierFilter !== 'ALL' && f.sensitivity !== tierFilter) return false;
      if (!q) return true;
      return (
        f.table.toLowerCase().includes(q) ||
        f.column.toLowerCase().includes(q) ||
        f.category.toLowerCase().includes(q) ||
        f.strategy.toLowerCase().includes(q)
      );
    });
  }, [findings, tierFilter, search]);

  const allFilteredSelected = filtered.length > 0 && filtered.every((f) => selected.has(findingKey(f)));

  function toggleAllFiltered() {
    setSelected((prev) => {
      const next = new Set(prev);
      if (allFilteredSelected) {
        for (const f of filtered) next.delete(findingKey(f));
      } else {
        for (const f of filtered) next.add(findingKey(f));
      }
      return next;
    });
  }

  function toggleOne(f: PiiFinding) {
    const k = findingKey(f);
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(k)) next.delete(k);
      else next.add(k);
      return next;
    });
  }

  async function handleApply() {
    const chosen = findings.filter((f) => selected.has(findingKey(f)));
    if (chosen.length === 0) return;
    setApplying(true);
    setError(null);
    try {
      const res = await api.applyPii(workspace, {
        config,
        findings: chosen,
        applyGenerationRules: applyGen,
        applyMaskingPolicy: applyMask,
        overwriteExisting: overwrite,
      });
      onApplyDraft(
        res.config,
        res.issues,
        `Added ${res.generationRulesAdded} synthetic rule(s) and ${res.maskingRulesAdded} masking rule(s) to draft — click Save to persist.`
      );
      onClose();
    } catch (e) {
      setError(String(e));
    } finally {
      setApplying(false);
    }
  }

  const counts = useMemo(
    () => ({
      high: findings.filter((f) => f.sensitivity === 'HIGH').length,
      med: findings.filter((f) => f.sensitivity === 'MEDIUM').length,
      low: findings.filter((f) => f.sensitivity === 'LOW').length,
    }),
    [findings]
  );

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      fillHeight
      title={
        <Group gap="xs" wrap="nowrap">
          <Text fw={700} size="sm">
            Auto-PII Classification &amp; Rule Binding
          </Text>
          <RuleExamplePopover ruleId="auto-pii" size="sm" />
        </Group>
      }
      icon={<ShieldAlert size={17} color="var(--mantine-color-orange-6)" aria-hidden="true" />}
      badge={
        findings.length > 0 ? (
          <Badge size="xs" variant="light" color="orange">
            {findings.length} detected
          </Badge>
        ) : null
      }
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Close
          </Button>
          {findings.length > 0 && (
            <Button
              size="xs"
              color="indigo"
              loading={applying}
              disabled={!canEdit || selected.size === 0 || (!applyGen && !applyMask)}
              leftSection={<ShieldCheck size={14} />}
              onClick={handleApply}
            >
              Apply Selected ({selected.size})
            </Button>
          )}
        </>
      }
    >
      <Stack gap="sm" style={{ flex: 1, minHeight: 0 }}>
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Text size="xs" c="dimmed">
            Scans table metadata for sensitive columns (for content-based SSN/Luhn/IBAN/email scanning, use the Zero-PII
            Profiler).
          </Text>
          <Button
            size="compact-xs"
            variant="default"
            loading={loading}
            leftSection={<RefreshCw size={12} />}
            onClick={() => void runScan()}
          >
            Re-scan
          </Button>
        </Group>

        {error && (
          <Alert color="red" icon={<AlertTriangle size={15} />} role="alert" aria-live="polite">
            <Group justify="space-between">
              <Text size="xs">{error}</Text>
              <Button size="compact-xs" variant="white" color="red" onClick={() => void runScan()}>
                Retry
              </Button>
            </Group>
          </Alert>
        )}

        {loading ? (
          <Group justify="center" py="xl">
            <Loader size="sm" />
            <Text size="xs" c="dimmed">
              Scanning schema columns for PII patterns...
            </Text>
          </Group>
        ) : findings.length === 0 ? (
          <Alert color="teal" icon={<ShieldCheck size={16} />} title="No PII columns detected">
            <Text size="xs">None of the current schema column names matched known PII/sensitive patterns.</Text>
          </Alert>
        ) : (
          <>
            <Group justify="space-between" wrap="wrap" gap="xs">
              <TextInput
                size="xs"
                placeholder="Filter by table, column, or category..."
                leftSection={<Search size={13} />}
                value={search}
                onChange={(e) => setSearch(e.currentTarget.value)}
                style={{ flex: 1, minWidth: 200 }}
              />
              <SegmentedControl
                size="xs"
                value={tierFilter}
                onChange={setTierFilter}
                data={[
                  { value: 'ALL', label: `All (${findings.length})` },
                  { value: 'HIGH', label: `High (${counts.high})` },
                  { value: 'MEDIUM', label: `Medium (${counts.med})` },
                  { value: 'LOW', label: `Low (${counts.low})` },
                ]}
              />
            </Group>

            <ScrollArea style={{ flex: 1, minHeight: 0 }} offsetScrollbars>
              <Table striped highlightOnHover verticalSpacing={7} fz="xs">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th w={32}>
                      <Checkbox
                        size="xs"
                        aria-label="Select all visible PII findings"
                        checked={allFilteredSelected}
                        onChange={toggleAllFiltered}
                      />
                    </Table.Th>
                    <Table.Th>Column</Table.Th>
                    <Table.Th style={{ whiteSpace: 'nowrap' }}>Category</Table.Th>
                    <Table.Th style={{ whiteSpace: 'nowrap' }}>Sensitivity</Table.Th>
                    <Table.Th style={{ whiteSpace: 'nowrap' }}>Confidence</Table.Th>
                    <Table.Th>Synthetic Rule</Table.Th>
                    <Table.Th style={{ whiteSpace: 'nowrap' }}>Mask Strategy</Table.Th>
                    <Table.Th w={28} />
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {filtered.map((f) => {
                    const key = findingKey(f);
                    return (
                      <Table.Tr key={key}>
                        <Table.Td>
                          <Checkbox
                            size="xs"
                            aria-label={`Select ${f.table}.${f.column}`}
                            checked={selected.has(key)}
                            onChange={() => toggleOne(f)}
                          />
                        </Table.Td>
                        <Table.Td>
                          <Text size="xs" ff="monospace" fw={600} lh={1.25}>
                            {f.column}
                          </Text>
                          <Text size="10px" ff="monospace" c="dimmed" lh={1.2}>
                            {f.table}
                          </Text>
                        </Table.Td>
                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                          <Badge size="xs" variant="light" color="indigo" style={{ flexShrink: 0 }}>
                            {f.category}
                          </Badge>
                        </Table.Td>
                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                          <Badge size="xs" color={sensitivityColor(f.sensitivity)} style={{ flexShrink: 0 }}>
                            {f.sensitivity}
                          </Badge>
                        </Table.Td>
                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                          <Text size="11px">
                            {Math.round(f.confidence * 100)}% ·{' '}
                            <Text span c="dimmed">
                              {sourceLabel(f.source)}
                            </Text>
                          </Text>
                        </Table.Td>
                        <Table.Td fz="11px" ff="monospace" style={{ whiteSpace: 'nowrap' }}>
                          {f.suggestedGeneratorType && f.suggestedGeneratorType !== 'RANGE'
                            ? `${f.suggestedGeneratorType}${f.suggestedProvider ? ` (${f.suggestedProvider})` : ''}`
                            : 'RANGE (keep curve)'}
                        </Table.Td>
                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                          <Badge size="xs" variant="outline" color="gray" style={{ flexShrink: 0 }}>
                            {f.strategy}
                          </Badge>
                        </Table.Td>
                        <Table.Td>
                          <Tooltip label={f.reason || 'Matched PII heuristic'} multiline maw={240}>
                            <ActionIcon size="xs" variant="subtle" color="indigo" aria-label="Detection reason">
                              <Info size={13} />
                            </ActionIcon>
                          </Tooltip>
                        </Table.Td>
                      </Table.Tr>
                    );
                  })}
                </Table.Tbody>
              </Table>
            </ScrollArea>

            <Group gap="md" wrap="wrap">
              <Switch
                size="xs"
                label="Apply synthetic Faker/Pattern rules"
                checked={applyGen}
                onChange={(e) => setApplyGen(e.currentTarget.checked)}
              />
              <Switch
                size="xs"
                label="Also add to Copy & Mask policy"
                checked={applyMask}
                onChange={(e) => setApplyMask(e.currentTarget.checked)}
              />
              <Switch
                size="xs"
                color="orange"
                label="Overwrite existing rules"
                checked={overwrite}
                onChange={(e) => setOverwrite(e.currentTarget.checked)}
              />
            </Group>
          </>
        )}
      </Stack>
    </StudioDrawer>
  );
}
