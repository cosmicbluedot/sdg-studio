import {
  Badge,
  Button,
  Checkbox,
  Group,
  Paper,
  PasswordInput,
  Select,
  SimpleGrid,
  Stack,
  Text,
  TextInput,
  ThemeIcon,
  Tooltip,
} from '@mantine/core';
import { Database, Layers, PlugZap } from 'lucide-react';
import { type BulkLoadMode, type DataSourceConfig, formatDialectLabel, type JdbcTargetSpec } from '../../types';
import { RuleExamplePopover } from '../RuleExamplePopover';

export interface JdbcTargetCardProps {
  ds: DataSourceConfig;
  color: string;
  spec: JdbcTargetSpec;
  testResult?: { ok: boolean; msg: string };
  testing: boolean;
  onUpdate: (patch: Partial<JdbcTargetSpec>) => void;
  onTest: () => void;
  onProvision: () => void;
}

export function JdbcTargetCard({
  ds,
  color,
  spec,
  testResult,
  testing,
  onUpdate,
  onTest,
  onProvision,
}: JdbcTargetCardProps) {
  const hasUrl = Boolean(spec.jdbcUrl.trim());
  return (
    <Paper withBorder p="sm" radius="md">
      <Stack gap="xs">
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Group gap="xs">
            <ThemeIcon size="sm" variant="light" color={color}>
              <Database size={13} aria-hidden="true" />
            </ThemeIcon>
            <Text size="sm" fw={600}>
              {ds.name}
            </Text>
            <Badge size="xs" color={color} variant="light">
              {formatDialectLabel(ds.dialect)}
            </Badge>
          </Group>
          <Group gap={6} wrap="nowrap">
            <Tooltip label="Enter a JDBC URL to inspect or create missing target tables" disabled={hasUrl}>
              <Button
                size="compact-xs"
                variant="light"
                color="indigo"
                disabled={!hasUrl}
                leftSection={<Layers size={12} aria-hidden="true" />}
                onClick={onProvision}
              >
                Provision Schema
              </Button>
            </Tooltip>
            <Button
              size="compact-xs"
              variant="default"
              leftSection={<PlugZap size={12} aria-hidden="true" />}
              loading={testing}
              onClick={onTest}
            >
              Test Connection
            </Button>
          </Group>
        </Group>

        {testResult && (
          <Text size="xs" c={testResult.ok ? 'teal' : 'red'} aria-live="polite">
            {testResult.msg}
          </Text>
        )}

        <TextInput
          size="xs"
          label="JDBC URL"
          placeholder={
            ds.dialect === 'MYSQL'
              ? 'jdbc:mysql://sdg-mysql:3306/sdg_analytics?allowPublicKeyRetrieval=true&useSSL=false'
              : 'jdbc:postgresql://sdg-postgres:5432/sdg_core'
          }
          value={spec.jdbcUrl}
          onChange={(e) => onUpdate({ jdbcUrl: e.currentTarget.value })}
        />

        <Group grow>
          <TextInput
            size="xs"
            label="Username"
            autoComplete="off"
            value={spec.username}
            onChange={(e) => onUpdate({ username: e.currentTarget.value })}
          />
          <PasswordInput
            size="xs"
            label="Password (memory only)"
            placeholder="Memory only or env: / file: / vault:"
            autoComplete="new-password"
            value={spec.password}
            onChange={(e) => onUpdate({ password: e.currentTarget.value })}
          />
        </Group>

        <SimpleGrid cols={2} spacing="xs">
          <Select
            size="xs"
            label="Write Mode"
            data={[
              { value: 'APPEND', label: 'Append safely (keep existing)' },
              { value: 'CLEAN_AND_LOAD', label: 'Clean & reload (delete first)' },
            ]}
            value={spec.loadMode}
            onChange={(v) => onUpdate({ loadMode: (v as 'APPEND' | 'CLEAN_AND_LOAD') ?? 'APPEND' })}
          />
          <Select
            size="xs"
            label={
              <Group gap={4} display="inline-flex" wrap="nowrap">
                <span>Load Engine</span>
                <RuleExamplePopover ruleId="bulk-loader" />
              </Group>
            }
            data={[
              { value: 'AUTO', label: 'Auto (native if eligible)' },
              { value: 'NATIVE_ONLY', label: 'Native Bulk Only (strict)' },
              { value: 'JDBC_BATCH', label: 'JDBC Batch (standard)' },
            ]}
            value={spec.bulkLoadMode ?? 'AUTO'}
            onChange={(v) => onUpdate({ bulkLoadMode: (v as BulkLoadMode) ?? 'AUTO' })}
          />
        </SimpleGrid>

        <Group gap="md" wrap="wrap">
          <Checkbox
            size="xs"
            label="Auto-create missing target tables before load"
            checked={Boolean(spec.provisionMissingTables)}
            onChange={(e) => onUpdate({ provisionMissingTables: e.currentTarget.checked })}
          />
          <Checkbox
            size="xs"
            label="Allow protected production host patterns"
            checked={Boolean(spec.allowProdOverride)}
            onChange={(e) => onUpdate({ allowProdOverride: e.currentTarget.checked })}
          />
          {(ds.dialect === 'MYSQL' || spec.jdbcUrl.toLowerCase().startsWith('jdbc:mysql:')) &&
            (spec.bulkLoadMode ?? 'AUTO') !== 'JDBC_BATCH' && (
              <Checkbox
                size="xs"
                label="Allow MySQL LOCAL INFILE (in-memory)"
                checked={Boolean(spec.allowLocalInfile)}
                onChange={(e) => onUpdate({ allowLocalInfile: e.currentTarget.checked })}
              />
            )}
        </Group>
      </Stack>
    </Paper>
  );
}
