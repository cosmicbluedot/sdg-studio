import { Alert, Badge, Button, Code, Group, Stack, Text, Tooltip } from '@mantine/core';
import { AlertTriangle, Database, Eye, RefreshCw, ShieldCheck } from 'lucide-react';
import type { CopyMaskDryRunPreview } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { PreviewDataTable } from '../preview/PreviewDataTable';
import { StudioDisclosureBand, StudioDrawer } from '../ui';

interface CopyMaskDryRunDrawerProps {
  opened: boolean;
  sourceUrl: string;
  targetUrl?: string;
  previewLoading: boolean;
  previewData: CopyMaskDryRunPreview | null;
  onRunPreview: () => void;
  onOpenProvisionModal?: () => void;
  onClose: () => void;
}

export function CopyMaskDryRunDrawer({
  opened,
  sourceUrl,
  targetUrl,
  previewLoading,
  previewData,
  onRunPreview,
  onOpenProvisionModal,
  onClose,
}: CopyMaskDryRunDrawerProps) {
  const missingTargetTables = previewData ? previewData.tables.filter((t) => !t.targetTableExists) : [];
  const hasTargetUrl = Boolean(targetUrl?.trim());

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      title="Dry-Run Masked Preview & Pre-Flight Check"
      subtitle="Reads up to 5 real rows per table in read-only mode, applies masking in memory, and checks Target compatibility without writing."
      icon={<Eye size={16} aria-hidden="true" />}
      badge={
        previewData ? (
          <Badge
            size="xs"
            color={previewData.zeroPiiLeakVerified ? 'teal' : 'orange'}
            variant="filled"
            leftSection={previewData.zeroPiiLeakVerified ? <ShieldCheck size={11} /> : <AlertTriangle size={11} />}
          >
            {previewData.zeroPiiLeakVerified ? 'Zero PII Leak Verified' : 'Review Possible PII Echo'}
          </Badge>
        ) : null
      }
      headerActions={
        <Button
          size="compact-xs"
          variant="light"
          color="indigo"
          leftSection={<RefreshCw size={12} aria-hidden="true" />}
          loading={previewLoading}
          disabled={!sourceUrl.trim()}
          onClick={onRunPreview}
        >
          Re-run Preview
        </Button>
      }
      footer={
        <>
          {hasTargetUrl && onOpenProvisionModal && (
            <Button
              size="xs"
              variant="default"
              leftSection={<Database size={13} aria-hidden="true" />}
              onClick={onOpenProvisionModal}
            >
              Provision Target Schema
            </Button>
          )}
          <Button size="xs" color="indigo" onClick={onClose}>
            Done
          </Button>
        </>
      }
    >
      <Stack gap="md">
        {!sourceUrl.trim() ? (
          <Alert color="orange" variant="light" py={8}>
            <Text size="xs">
              Enter a <b>Source JDBC URL</b> in <b>Connections &amp; Scope</b> before running a Dry-Run Preview.
            </Text>
          </Alert>
        ) : !previewData ? (
          <Stack align="center" gap="sm" py="xl">
            <Text size="xs" c="dimmed" ta="center">
              Run a read-only Dry-Run Preview to inspect masked rows and verify Target table compatibility.
            </Text>
            <Button
              size="xs"
              color="indigo"
              leftSection={<Eye size={14} aria-hidden="true" />}
              loading={previewLoading}
              onClick={onRunPreview}
            >
              Run Dry-Run Preview
            </Button>
          </Stack>
        ) : (
          <>
            {previewData.tables.every((t) => t.sourcePreviewed === 0) && (
              <Alert
                color="orange"
                variant="light"
                icon={<AlertTriangle size={16} />}
                title="0 rows found in Source database"
              >
                <Text size="xs">
                  None of the scoped source table(s) currently have rows matching your filter. Load rows into the source
                  DB first or clear your <code>WHERE</code> clause.
                </Text>
              </Alert>
            )}

            <Group gap="xs" wrap="wrap">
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
                  <Text size="xs">Provision missing tables now so migration loads cleanly without table errors.</Text>
                  <Tooltip label="Configure Target JDBC URL first" disabled={hasTargetUrl}>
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

            <Stack gap="xs">
              {previewData.tables.map((tbl, idx) => {
                const maskedSet = new Set(tbl.maskedColumns.map((c) => c.toUpperCase()));
                const hasIssue = !tbl.targetTableExists || tbl.targetWarnings.length > 0 || tbl.piiLeaksDetected > 0;
                const defaultOpen = hasIssue || previewData.tables.length <= 3 || idx === 0;
                return (
                  <StudioDisclosureBand
                    key={tbl.table}
                    title={tbl.table}
                    defaultOpened={defaultOpen}
                    badge={
                      <Group gap={6} wrap="nowrap">
                        <Badge size="xs" color="teal" variant="light">
                          {tbl.maskedColumns.length} masked
                        </Badge>
                        {!tbl.targetTableExists && (
                          <Badge size="xs" color="red" variant="filled">
                            Missing on Target DB
                          </Badge>
                        )}
                        {tbl.targetWarnings.length > 0 && (
                          <Badge size="xs" color="orange" variant="light">
                            {tbl.targetWarnings.length} warning{tbl.targetWarnings.length === 1 ? '' : 's'}
                          </Badge>
                        )}
                      </Group>
                    }
                    summary={`${tbl.sourcePreviewed} sample row${tbl.sourcePreviewed === 1 ? '' : 's'}`}
                  >
                    <Stack gap="xs">
                      {tbl.targetWarnings.length > 0 && (
                        <Alert color="orange" variant="light" py={6}>
                          {withStableKeys(tbl.targetWarnings, (w) => w).map(({ item: w, key }) => (
                            <Text key={key} size="xs">
                              • {w}
                            </Text>
                          ))}
                        </Alert>
                      )}
                      <PreviewDataTable
                        ariaLabel={`Masked dry-run preview rows for ${tbl.table}`}
                        columns={tbl.columns}
                        rows={tbl.maskedRows}
                        highlights={tbl.columns
                          .filter((c) => maskedSet.has(c.toUpperCase()))
                          .map((column) => ({
                            column,
                            generatorType: '',
                            primaryKey: false,
                            foreignKey: false,
                            hasMask: true,
                            hasCheckConstraint: false,
                          }))}
                        emptyMessage={`No sample rows previewed for ${tbl.table}.`}
                        maxHeight={260}
                      />
                    </Stack>
                  </StudioDisclosureBand>
                );
              })}
            </Stack>
          </>
        )}
      </Stack>
    </StudioDrawer>
  );
}
