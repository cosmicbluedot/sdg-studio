import {
  Alert,
  Badge,
  Button,
  Group,
  Loader,
  Paper,
  ScrollArea,
  Stack,
  Table,
  Text,
  Tooltip,
  UnstyledButton,
  VisuallyHidden,
} from '@mantine/core';
import {
  AlertTriangle,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
} from 'lucide-react';
import { useMemo, useState } from 'react';
import type { PiiPolicyReport } from '../../api/runsApi';
import {
  type AutoMaskFindingTarget,
  buildMatrixRows,
  extractAutoMaskTargets,
  formatBucketTooltip,
  PII_BUCKETS,
  summarizeBucket,
} from './piiMatrixHelpers';

export type { AutoMaskFindingTarget } from './piiMatrixHelpers';
export { classifyPiiBucket } from './piiMatrixHelpers';

export interface CopyMaskPiiMatrixProps {
  report: PiiPolicyReport | null;
  loading?: boolean;
  activeTable: string | null;
  knownTables?: string[];
  canEdit?: boolean;
  onSelectTable: (tableFq: string) => void;
  onAutoMaskUnmasked: (targets: AutoMaskFindingTarget[]) => void;
}

export function CopyMaskPiiMatrix({
  report,
  loading = false,
  activeTable,
  knownTables = [],
  canEdit = true,
  onSelectTable,
  onAutoMaskUnmasked,
}: CopyMaskPiiMatrixProps) {
  const rows = useMemo(() => buildMatrixRows(report, knownTables), [report, knownTables]);
  const autoMaskTargets = useMemo(() => extractAutoMaskTargets(report, knownTables), [report, knownTables]);
  const [expandedWhenPassing, setExpandedWhenPassing] = useState(false);

  if (!report) return null;

  const hasBlockers = report.unmaskedBlockers > 0;
  const hasDrift = report.fkDriftWarnings > 0;
  const isPassing = !hasBlockers && !hasDrift;
  const showTable = !isPassing || expandedWhenPassing;

  return (
    <Paper component="section" withBorder p="sm" radius="md" aria-label="PII Coverage Matrix">
      <Stack gap="xs">
        <Group justify="space-between" align="center" wrap="wrap" gap="xs">
          <Group gap="xs" wrap="wrap">
            <Text size="xs" fw={700}>
              PII Coverage Matrix
            </Text>
            <Text size="xs" c="dimmed" className="sdg-num">
              {report.totalTablesEvaluated} table{report.totalTablesEvaluated === 1 ? '' : 's'} · {report.maskedColumns}
              /{report.detectedPiiColumns} masked
              {report.exemptedColumns > 0 ? ` · ${report.exemptedColumns} exempted` : ''}
            </Text>
            {loading && <Loader size={12} color="indigo" role="status" aria-label="Refreshing PII coverage matrix" />}
          </Group>
          <Group gap={6} wrap="wrap">
            {isPassing && (
              <>
                <Badge
                  size="xs"
                  color="teal"
                  variant="light"
                  leftSection={<ShieldCheck size={11} aria-hidden="true" />}
                >
                  Policy Gate Passing
                </Badge>
                {rows.length > 0 && (
                  <Button
                    size="compact-xs"
                    variant="subtle"
                    color="gray"
                    leftSection={
                      expandedWhenPassing ? (
                        <ChevronDown size={12} aria-hidden="true" />
                      ) : (
                        <ChevronRight size={12} aria-hidden="true" />
                      )
                    }
                    onClick={() => setExpandedWhenPassing((prev) => !prev)}
                  >
                    {expandedWhenPassing ? 'Hide Matrix' : 'Expand Matrix'}
                  </Button>
                )}
              </>
            )}
            {hasDrift && (
              <Badge
                size="xs"
                color="orange"
                variant="light"
                leftSection={<AlertTriangle size={11} aria-hidden="true" />}
              >
                ▲ {report.fkDriftWarnings} FK Drift
              </Badge>
            )}
            {hasBlockers && (
              <Badge size="xs" color="red" variant="light" leftSection={<ShieldAlert size={11} aria-hidden="true" />}>
                ✕ {report.unmaskedBlockers} Unmasked
              </Badge>
            )}
          </Group>
        </Group>

        {hasBlockers && (
          <Alert
            color="red"
            variant="light"
            radius="sm"
            p="xs"
            role="alert"
            icon={<ShieldAlert size={15} aria-hidden="true" />}
          >
            <Group justify="space-between" align="center" wrap="wrap" gap="xs">
              <Text size="xs" fw={500}>
                Copy &amp; Mask execute is blocked until unmasked PII columns are masked or exempted.
              </Text>
              <Tooltip label="Requires EDITOR or PROJECT_ADMIN access to modify PII masking policy" disabled={canEdit}>
                <Button
                  size="compact-xs"
                  color="red"
                  leftSection={<Sparkles size={12} aria-hidden="true" />}
                  disabled={!canEdit || autoMaskTargets.length === 0}
                  onClick={() => onAutoMaskUnmasked(autoMaskTargets)}
                >
                  Auto-Mask Unmasked Columns
                </Button>
              </Tooltip>
            </Group>
          </Alert>
        )}

        {showTable &&
          (rows.length === 0 ? (
            <Group gap={6} py={4}>
              <CheckCircle2 size={14} color="var(--mantine-color-teal-6)" aria-hidden="true" />
              <Text size="xs" c="dimmed">
                No PII findings detected across scoped tables.
              </Text>
            </Group>
          ) : (
            <ScrollArea mah={260} type="auto">
              <Table fz="xs" withTableBorder highlightOnHover aria-label="Table by PII category coverage">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th scope="col">Table</Table.Th>
                    {PII_BUCKETS.map((b) => (
                      <Table.Th key={b.key} scope="col" title={b.hint}>
                        {b.label}
                      </Table.Th>
                    ))}
                    <Table.Th scope="col">FK Coherence</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {rows.map((row) => {
                    const isSelected = activeTable?.toUpperCase() === row.tableKey.toUpperCase();
                    return (
                      <Table.Tr
                        key={row.tableKey}
                        style={
                          isSelected
                            ? { backgroundColor: 'color-mix(in oklab, var(--mantine-color-indigo-6) 8%, transparent)' }
                            : undefined
                        }
                      >
                        <Table.Td>
                          <UnstyledButton
                            type="button"
                            aria-pressed={isSelected}
                            onClick={() => onSelectTable(row.tableKey)}
                            style={{
                              fontFamily: 'var(--mantine-font-family-monospace)',
                              fontSize: 'var(--mantine-font-size-xs)',
                              fontWeight: isSelected ? 700 : 600,
                              color: isSelected ? 'var(--mantine-color-indigo-light-color)' : 'inherit',
                              textAlign: 'left',
                              padding: '2px 4px',
                              borderRadius: 4,
                            }}
                          >
                            {row.displayLabel}
                          </UnstyledButton>
                        </Table.Td>
                        {PII_BUCKETS.map((bucket) => {
                          const cellFindings = row.buckets[bucket.key];
                          if (cellFindings.length === 0) {
                            return (
                              <Table.Td key={bucket.key}>
                                <Text size="xs" c="dimmed">
                                  <span aria-hidden="true">—</span>
                                  <VisuallyHidden>No {bucket.label} findings</VisuallyHidden>
                                </Text>
                              </Table.Td>
                            );
                          }
                          const c = summarizeBucket(cellFindings);
                          return (
                            <Table.Td key={bucket.key}>
                              <Tooltip label={formatBucketTooltip(cellFindings)} multiline maw={340}>
                                <UnstyledButton
                                  type="button"
                                  onClick={() => onSelectTable(row.tableKey)}
                                  style={{ display: 'inline-flex', flexWrap: 'wrap', gap: 4, borderRadius: 4 }}
                                >
                                  {c.unmasked > 0 && (
                                    <Badge size="xs" color="red" variant="light">
                                      ✕ {c.unmasked} Unmasked
                                    </Badge>
                                  )}
                                  {c.fpe > 0 && (
                                    <Badge size="xs" color="indigo" variant="light">
                                      {c.fpe > 1 ? `FF1 · ${c.fpe}` : 'FF1'}
                                    </Badge>
                                  )}
                                  {c.hmac > 0 && (
                                    <Badge size="xs" color="cyan" variant="light">
                                      {c.hmac > 1 ? `HMAC · ${c.hmac}` : 'HMAC'}
                                    </Badge>
                                  )}
                                  {c.masked > 0 && (
                                    <Badge size="xs" color="teal" variant="light">
                                      {c.masked > 1 ? `Masked · ${c.masked}` : 'Masked'}
                                    </Badge>
                                  )}
                                  {c.exempted > 0 && (
                                    <Badge size="xs" color="gray" variant="light">
                                      {c.exempted > 1 ? `Exempted · ${c.exempted}` : 'Exempted'}
                                    </Badge>
                                  )}
                                  <VisuallyHidden>
                                    {' '}
                                    in {row.displayLabel} {bucket.label}
                                  </VisuallyHidden>
                                </UnstyledButton>
                              </Tooltip>
                            </Table.Td>
                          );
                        })}
                        <Table.Td>
                          {row.driftFindings.length > 0 ? (
                            <Tooltip
                              label={row.driftFindings
                                .map((f) => f.fkCoherenceDetail || `${f.column}: FK masking strategy mismatch`)
                                .join(' · ')}
                              multiline
                              maw={380}
                            >
                              <UnstyledButton
                                type="button"
                                onClick={() => onSelectTable(row.tableKey)}
                                style={{ borderRadius: 4 }}
                              >
                                <Badge size="xs" color="orange" variant="light">
                                  ▲ FK Drift{row.driftFindings.length > 1 ? ` (${row.driftFindings.length})` : ''}
                                </Badge>
                                <VisuallyHidden> in {row.displayLabel}</VisuallyHidden>
                              </UnstyledButton>
                            </Tooltip>
                          ) : (
                            <Text size="xs" c="dimmed">
                              Coherent
                            </Text>
                          )}
                        </Table.Td>
                      </Table.Tr>
                    );
                  })}
                </Table.Tbody>
              </Table>
            </ScrollArea>
          ))}
      </Stack>
    </Paper>
  );
}
