import { ActionIcon, Button, Card, Group, Paper, SimpleGrid, Stack, Text, ThemeIcon, Title } from '@mantine/core';
import { Activity, Database, ShieldAlert, Sparkles, Upload, X } from 'lucide-react';
import type { DialectType } from '../../types';

interface PostImportSmartStripProps {
  tableCount: number;
  canEdit: boolean;
  onOpenSmartRules?: () => void;
  onOpenAutoPii?: () => void;
  onDismiss: () => void;
}

export function PostImportSmartStrip({
  tableCount,
  canEdit,
  onOpenSmartRules,
  onOpenAutoPii,
  onDismiss,
}: PostImportSmartStripProps) {
  return (
    <Paper
      withBorder
      p="sm"
      radius="md"
      data-testid="post-import-strip"
      style={{
        background: 'var(--sdg-surface-subtle)',
        borderLeft: '3px solid var(--mantine-color-indigo-6)',
      }}
    >
      <Group justify="space-between" align="center" wrap="wrap" gap="sm">
        <Group gap="sm" wrap="nowrap" style={{ minWidth: 0 }}>
          <ThemeIcon size="md" radius="md" variant="light" color="indigo" style={{ flexShrink: 0 }}>
            <Sparkles size={15} aria-hidden="true" />
          </ThemeIcon>
          <div style={{ minWidth: 0 }}>
            <Text size="xs" fw={600}>
              Schema loaded ({tableCount.toLocaleString()} table{tableCount === 1 ? '' : 's'}) — configure rules in one
              click
            </Text>
            <Text size="11px" c="dimmed">
              Let SDG infer realistic generators and relationships or scan columns for PII before your first run.
            </Text>
          </div>
        </Group>
        <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
          {canEdit && onOpenSmartRules && (
            <Button
              size="xs"
              variant="light"
              color="indigo"
              leftSection={<Sparkles size={13} aria-hidden="true" />}
              onClick={onOpenSmartRules}
            >
              Auto-Configure Rules
            </Button>
          )}
          {onOpenAutoPii && (
            <Button
              size="xs"
              variant="default"
              leftSection={<ShieldAlert size={13} aria-hidden="true" />}
              onClick={onOpenAutoPii}
            >
              Auto-PII Scan
            </Button>
          )}
          <ActionIcon size="sm" variant="subtle" color="gray" aria-label="Dismiss setup strip" onClick={onDismiss}>
            <X size={14} />
          </ActionIcon>
        </Group>
      </Group>
    </Paper>
  );
}

interface Day0OnboardingGridProps {
  workspace: string;
  canEdit: boolean;
  primaryDsId?: string;
  defaultDialect: DialectType;
  onOpenUploadDdl: (dataSourceId?: string) => void;
  onOpenLiveDb: (dataSourceId?: string, dialect?: DialectType) => void;
  onOpenZeroPiiProfiler?: () => void;
}

export function Day0OnboardingGrid({
  workspace,
  canEdit,
  primaryDsId,
  defaultDialect,
  onOpenUploadDdl,
  onOpenLiveDb,
  onOpenZeroPiiProfiler,
}: Day0OnboardingGridProps) {
  return (
    <Card withBorder shadow="xs" padding="lg" data-testid="day0-onboarding">
      <Stack gap="md">
        <div>
          <Title order={4}>Get started with {workspace}</Title>
          <Text size="xs" c="dimmed" mt={2}>
            Load your first relational schema to unlock table rules, ER diagrams, live previews, and synthetic data
            runs.
          </Text>
        </div>
        <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="md">
          <Paper withBorder p="md" radius="md" className="sdg-day0-card">
            <Stack gap="sm" justify="space-between" h="100%">
              <Stack gap="xs">
                <ThemeIcon size="lg" radius="md" variant="light" color="indigo">
                  <Upload size={18} aria-hidden="true" />
                </ThemeIcon>
                <Text size="sm" fw={600}>
                  Upload DDL
                </Text>
                <Text size="xs" c="dimmed">
                  Drop or paste <code>.sql</code>, <code>dbt manifest.json</code>, Flyway, or Liquibase files to parse
                  tables, keys, and constraints locally.
                </Text>
              </Stack>
              <Button
                size="xs"
                variant="filled"
                color="indigo"
                disabled={!canEdit}
                leftSection={<Upload size={13} aria-hidden="true" />}
                onClick={() => onOpenUploadDdl(primaryDsId)}
              >
                Upload DDL
              </Button>
            </Stack>
          </Paper>

          <Paper withBorder p="md" radius="md" className="sdg-day0-card">
            <Stack gap="sm" justify="space-between" h="100%">
              <Stack gap="xs">
                <ThemeIcon size="lg" radius="md" variant="light" color="teal">
                  <Database size={18} aria-hidden="true" />
                </ThemeIcon>
                <Text size="sm" fw={600}>
                  Introspect Live DB
                </Text>
                <Text size="xs" c="dimmed">
                  Connect over JDBC to snapshot PostgreSQL, MariaDB, CockroachDB, DuckDB, ClickHouse, Oracle, SQL
                  Server, MySQL, or DB2 schemas.
                </Text>
              </Stack>
              <Button
                size="xs"
                variant="default"
                disabled={!canEdit}
                leftSection={<Database size={13} aria-hidden="true" />}
                onClick={() => onOpenLiveDb(primaryDsId, defaultDialect)}
              >
                Introspect Live DB
              </Button>
            </Stack>
          </Paper>

          <Paper withBorder p="md" radius="md" className="sdg-day0-card">
            <Stack gap="sm" justify="space-between" h="100%">
              <Stack gap="xs">
                <ThemeIcon size="lg" radius="md" variant="light" color="violet">
                  <Activity size={18} aria-hidden="true" />
                </ThemeIcon>
                <Text size="sm" fw={600}>
                  Zero-PII Profile
                </Text>
                <Text size="xs" c="dimmed">
                  Learn statistical curves, frequencies, and correlations from a DB, CSV, or air-gapped{' '}
                  <code>profile.json</code>.
                </Text>
              </Stack>
              <Button
                size="xs"
                variant="default"
                disabled={!canEdit || !onOpenZeroPiiProfiler}
                leftSection={<Activity size={13} aria-hidden="true" />}
                onClick={() => onOpenZeroPiiProfiler?.()}
              >
                Zero-PII Profile
              </Button>
            </Stack>
          </Paper>
        </SimpleGrid>
      </Stack>
    </Card>
  );
}
