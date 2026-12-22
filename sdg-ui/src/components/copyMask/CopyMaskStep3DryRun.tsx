import { Alert, Badge, Button, Code, Group, Paper, ScrollArea, Stack, Table, Text, Tooltip } from '@mantine/core';
import { AlertTriangle, ArrowRight, Database, Eye, ShieldCheck } from 'lucide-react';
import type { CopyMaskDryRunPreview } from '../../types';
import { withStableKeys } from '../../utils/listKeys';

interface CopyMaskStep3DryRunProps {
  sourceUrl: string;
  targetUrl?: string;
  previewLoading: boolean;
  previewData: CopyMaskDryRunPreview | null;
  onRunPreview: () => void;
  onOpenProvisionModal?: () => void;
  onBack: () => void;
  onNext: () => void;
}

export function CopyMaskStep3DryRun({
  sourceUrl,
  targetUrl,
  previewLoading,
  previewData,
  onRunPreview,
  onOpenProvisionModal,
  onBack,
  onNext,
}: CopyMaskStep3DryRunProps) {
  const missingTargetTables = previewData ? previewData.tables.filter((t) => !t.targetTableExists) : [];
  const hasTargetUrl = Boolean(targetUrl?.trim());
  return (
    <Stack gap="md">
      <Group justify="space-between" align="flex-start" wrap="wrap" gap="md">
        <div style={{ flex: 1, minWidth: 0 }}>
          <Text size="sm" fw={700}>
            Dry-Run Masked Preview &amp; Target Pre-Flight Check
          </Text>
          <Text size="xs" c="dimmed">
            Reads up to 5 real rows per table in read-only mode, applies your HMAC-SHA256 policy in memory, verifies
            zero PII leaks, and inspects Target table compatibility without writing a single row.
          </Text>
        </div>
        <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
          {hasTargetUrl && onOpenProvisionModal && (
            <Button
              variant="default"
              size="sm"
              leftSection={<Database size={14} aria-hidden="true" />}
              onClick={onOpenProvisionModal}
            >
              Provision Target Schema
            </Button>
          )}
          <Button
            color="indigo"
            size="sm"
            leftSection={<Eye size={15} aria-hidden="true" />}
            loading={previewLoading}
            disabled={!sourceUrl.trim()}
            onClick={onRunPreview}
          >
            Run Dry-Run Preview
          </Button>
        </Group>
      </Group>

      {!sourceUrl.trim() && (
        <Alert color="orange" variant="light" py={8}>
          <Text size="xs">
            Enter a <b>Source JDBC URL</b> in <b>Step 1</b> before running a Dry-Run Preview.
          </Text>
        </Alert>
      )}

      {previewData ? (
        <Stack gap="md">
          {previewData.tables.every((t) => t.sourcePreviewed === 0) && (
            <Alert
              color="orange"
              variant="light"
              icon={<AlertTriangle size={16} />}
              title="0 rows found in Source database"
            >
              <Text size="xs">
                None of the scoped source table(s) currently have rows matching your filter. Load rows into the source
                DB first (e.g., via <b>Direct DB (JDBC)</b> in <b>Generate &amp; Runs</b>) or clear your{' '}
                <code>WHERE</code> clause.
              </Text>
            </Alert>
          )}

          <Group gap="xs" wrap="wrap">
            <Badge
              color={previewData.zeroPiiLeakVerified ? 'teal' : 'orange'}
              variant="filled"
              leftSection={previewData.zeroPiiLeakVerified ? <ShieldCheck size={12} /> : <AlertTriangle size={12} />}
            >
              {previewData.zeroPiiLeakVerified ? 'Zero PII Leak Verified' : 'Review Possible PII Echo'}
            </Badge>
            <Badge color="indigo" variant="light">
              FK Mode: {previewData.fkMode}
            </Badge>
            <Badge color="gray" variant="light">
              {previewData.tables.length} Table{previewData.tables.length === 1 ? '' : 's'} Scoped
            </Badge>
            {previewData.targetChecked && (
              <Badge color="gray" variant="light">
                Target Metadata Checked
              </Badge>
            )}
          </Group>

          {missingTargetTables.length > 0 && onOpenProvisionModal && (
            <Alert
              color="indigo"
              variant="light"
              icon={<Database size={16} aria-hidden="true" />}
              title={`${missingTargetTables.length} table${missingTargetTables.length === 1 ? '' : 's'} missing on Target DB`}
            >
              <Group justify="space-between" align="center" wrap="wrap" gap="xs">
                <Text size="xs">
                  Provision missing tables now so Step 4 loads cleanly without missing-table errors.
                </Text>
                <Tooltip label="Configure Target JDBC URL in Step 1 first" disabled={hasTargetUrl}>
                  <Button
                    size="compact-xs"
                    color="indigo"
                    variant="filled"
                    disabled={!hasTargetUrl}
                    leftSection={<Database size={12} aria-hidden="true" />}
                    onClick={onOpenProvisionModal}
                  >
                    Inspect &amp; Provision Target Schema
                  </Button>
                </Tooltip>
              </Group>
            </Alert>
          )}

          {previewData.plannedFkStatements.length > 0 && (
            <Alert color="orange" variant="light" title="Planned Target FK Suspend Statements">
              <Code block>{previewData.plannedFkStatements.join(';\n')};</Code>
            </Alert>
          )}

          <ScrollArea.Autosize mah={460}>
            <Stack gap="md">
              {previewData.tables.map((tbl) => {
                const maskedSet = new Set(tbl.maskedColumns.map((c) => c.toUpperCase()));
                return (
                  <Paper key={tbl.table} withBorder p="sm" radius="md">
                    <Group justify="space-between" mb="xs">
                      <Group gap="xs">
                        <Text size="sm" fw={700} ff="monospace">
                          {tbl.table}
                        </Text>
                        <Badge size="xs" color="teal" variant="light">
                          {tbl.maskedColumns.length} masked col{tbl.maskedColumns.length === 1 ? '' : 's'}
                        </Badge>
                        {!tbl.targetTableExists && (
                          <Badge size="xs" color="red" variant="filled">
                            Missing on Target DB
                          </Badge>
                        )}
                      </Group>
                      <Text size="xs" c="dimmed">
                        {tbl.sourcePreviewed} sample row{tbl.sourcePreviewed === 1 ? '' : 's'}
                      </Text>
                    </Group>

                    {tbl.targetWarnings.length > 0 && (
                      <Alert color="orange" variant="light" py={6} mb="xs">
                        {withStableKeys(tbl.targetWarnings, (w) => w).map(({ item: w, key }) => (
                          <Text key={key} size="xs">
                            • {w}
                          </Text>
                        ))}
                      </Alert>
                    )}

                    <ScrollArea type="auto">
                      <Table striped withTableBorder fz="xs" style={{ whiteSpace: 'nowrap' }}>
                        <Table.Thead>
                          <Table.Tr>
                            {tbl.columns.map((c) => {
                              const isMasked = maskedSet.has(c.toUpperCase());
                              return (
                                <Table.Th key={c} ff="monospace">
                                  <Group gap={4} wrap="nowrap">
                                    <span>{c}</span>
                                    {isMasked && (
                                      <Badge size="xs" color="teal" variant="filled">
                                        MASKED
                                      </Badge>
                                    )}
                                  </Group>
                                </Table.Th>
                              );
                            })}
                          </Table.Tr>
                        </Table.Thead>
                        <Table.Tbody>
                          {withStableKeys(tbl.maskedRows, (row) =>
                            tbl.columns.map((c) => String(row[c] ?? '')).join('\x1f')
                          ).map(({ item: row, key }) => (
                            <Table.Tr key={key}>
                              {tbl.columns.map((c) => {
                                const isMasked = maskedSet.has(c.toUpperCase());
                                const val = row[c];
                                return (
                                  <Table.Td
                                    key={c}
                                    ff="monospace"
                                    style={
                                      isMasked
                                        ? { background: 'var(--mantine-color-teal-light)', fontWeight: 600 }
                                        : undefined
                                    }
                                  >
                                    {val === null || val === undefined ? (
                                      <Text span c="dimmed" fs="italic" fz="xs">
                                        NULL
                                      </Text>
                                    ) : (
                                      String(val)
                                    )}
                                  </Table.Td>
                                );
                              })}
                            </Table.Tr>
                          ))}
                        </Table.Tbody>
                      </Table>
                    </ScrollArea>
                  </Paper>
                );
              })}
            </Stack>
          </ScrollArea.Autosize>
        </Stack>
      ) : (
        <Paper withBorder p="xl" radius="md" ta="center">
          <Text size="sm" c="dimmed">
            Click <b>Run Dry-Run Preview</b> above to inspect masked output and verify Target compatibility before
            migrating.
          </Text>
        </Paper>
      )}

      <Group justify="space-between">
        <Button variant="default" size="xs" onClick={onBack}>
          Back
        </Button>
        <Button rightSection={<ArrowRight size={14} />} color="indigo" onClick={onNext}>
          Next: Execute &amp; Audit
        </Button>
      </Group>
    </Stack>
  );
}
