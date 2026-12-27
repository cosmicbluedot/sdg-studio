import { Badge, Button, Chip, Group, PasswordInput, Select, Stack, Text, TextInput } from '@mantine/core';
import { Database, PlugZap } from 'lucide-react';
import { useOptionalAppMetadata } from '../../hooks/useProjectQueries';
import { type DataSourceConfig, type ExportFormat, formatDialectLabel } from '../../types';
import { StudioDrawer } from '../ui';
import { FORMAT_OPTIONS, jdbcUrlPlaceholderForDialect, type SessionCreds } from './copyMaskConstants';

export type ConnectionDrawerKind = 'source' | 'target';

interface CopyMaskConnectionDrawerProps {
  kind: ConnectionDrawerKind | null;
  effectiveSources: DataSourceConfig[];
  creds: SessionCreds;
  formats: ExportFormat[];
  pluginFormats?: string[];
  testingSource: boolean;
  testingTarget: boolean;
  sourceTestMsg: { ok: boolean; msg: string } | null;
  targetTestMsg: { ok: boolean; msg: string } | null;
  onUpdateCreds: (patch: Partial<SessionCreds>) => void;
  onFormatsChange: (formats: ExportFormat[]) => void;
  onPluginFormatsChange?: (formats: string[]) => void;
  onTestConnection: (which: 'source' | 'target') => void;
  onOpenProvisionModal?: () => void;
  onClose: () => void;
}

export function CopyMaskConnectionDrawer({
  kind,
  effectiveSources,
  creds,
  formats,
  pluginFormats = [],
  testingSource,
  testingTarget,
  sourceTestMsg,
  targetTestMsg,
  onUpdateCreds,
  onFormatsChange,
  onPluginFormatsChange,
  onTestConnection,
  onOpenProvisionModal,
  onClose,
}: CopyMaskConnectionDrawerProps) {
  const metadata = useOptionalAppMetadata();
  const availablePluginFormats = metadata?.pluginExportFormats ?? [];
  const isSource = kind === 'source';
  const needsJdbc = formats.includes('JDBC');
  const isCleanAndLoad = needsJdbc && creds.targetLoadMode === 'CLEAN_AND_LOAD';
  const activeDialect = effectiveSources.find((d) => d.id === creds.sourceDsId)?.dialect;
  const sourcePlaceholder = jdbcUrlPlaceholderForDialect(activeDialect, 'source');
  const targetPlaceholder = jdbcUrlPlaceholderForDialect(activeDialect, 'target');

  return (
    <StudioDrawer
      opened={kind !== null}
      onClose={onClose}
      tier="narrow"
      title={isSource ? 'Configure Source Database' : 'Configure Target Destination'}
      subtitle="Credentials stay in session memory only — never written to sdg-project.yaml."
      icon={
        <Database
          size={16}
          color={`var(--mantine-color-${isSource ? 'teal' : isCleanAndLoad ? 'red' : 'indigo'}-6)`}
          aria-hidden="true"
        />
      }
      badge={
        <Badge size="xs" color={isSource ? 'teal' : isCleanAndLoad ? 'red' : 'indigo'} variant="light">
          {isSource ? 'READ-ONLY' : isCleanAndLoad ? 'DESTRUCTIVE WRITE' : 'WRITE'}
        </Badge>
      }
      footer={
        <Group justify="space-between" w="100%" wrap="wrap" gap="xs">
          {isSource ? (
            <Button
              size="xs"
              variant="default"
              leftSection={<PlugZap size={13} aria-hidden="true" />}
              loading={testingSource}
              onClick={() => onTestConnection('source')}
            >
              Test Source
            </Button>
          ) : needsJdbc ? (
            <Group gap="xs" wrap="wrap">
              <Button
                size="xs"
                variant="default"
                leftSection={<PlugZap size={13} aria-hidden="true" />}
                loading={testingTarget}
                onClick={() => onTestConnection('target')}
              >
                Test Target
              </Button>
              {creds.targetUrl.trim() && onOpenProvisionModal && (
                <Button
                  size="xs"
                  variant="subtle"
                  color="indigo"
                  leftSection={<Database size={13} aria-hidden="true" />}
                  onClick={() => {
                    onClose();
                    onOpenProvisionModal();
                  }}
                >
                  Provision Schema
                </Button>
              )}
            </Group>
          ) : (
            <span />
          )}
          <Button size="xs" color="indigo" onClick={onClose}>
            Done
          </Button>
        </Group>
      }
    >
      {isSource ? (
        <Stack gap="sm">
          {sourceTestMsg && (
            <Text size="xs" c={sourceTestMsg.ok ? 'teal' : 'red'}>
              {sourceTestMsg.msg}
            </Text>
          )}

          {effectiveSources.length > 1 && (
            <Select
              size="xs"
              label="Project Data Source"
              data={effectiveSources.map((ds) => ({
                value: ds.id,
                label: `${ds.name} (${formatDialectLabel(ds.dialect)})`,
              }))}
              value={creds.sourceDsId}
              onChange={(v) => {
                if (!v) return;
                const found = effectiveSources.find((d) => d.id === v);
                onUpdateCreds({ sourceDsId: v, sourceUrl: found?.jdbcUrl ?? '' });
              }}
            />
          )}

          <TextInput
            size="xs"
            label="Source JDBC URL"
            placeholder={sourcePlaceholder}
            value={creds.sourceUrl}
            onChange={(e) => onUpdateCreds({ sourceUrl: e.currentTarget.value })}
          />

          <Group grow>
            <TextInput
              size="xs"
              label="Read-Only Username"
              autoComplete="off"
              value={creds.sourceUser}
              onChange={(e) => onUpdateCreds({ sourceUser: e.currentTarget.value })}
            />
            <PasswordInput
              size="xs"
              label="Password or Secret Ref"
              placeholder="Memory only or env: / file: / vault:"
              autoComplete="new-password"
              value={creds.sourcePass}
              onChange={(e) => onUpdateCreds({ sourcePass: e.currentTarget.value })}
            />
          </Group>

          <Text size="xs" c="dimmed">
            SDG enforces read-only JDBC connections and only issues <code>SELECT</code> queries against the source
            database.
          </Text>
        </Stack>
      ) : (
        <Stack gap="sm">
          {targetTestMsg && (
            <Text size="xs" c={targetTestMsg.ok ? 'teal' : 'red'}>
              {targetTestMsg.msg}
            </Text>
          )}

          <Stack gap={6}>
            <Text size="xs" fw={600}>
              Output Formats
            </Text>
            <Chip.Group multiple value={formats} onChange={(v) => onFormatsChange(v as ExportFormat[])}>
              <Group gap={6}>
                {FORMAT_OPTIONS.map((opt) => (
                  <Chip key={opt.value} value={opt.value} size="xs" variant="light">
                    {opt.label}
                  </Chip>
                ))}
              </Group>
            </Chip.Group>
          </Stack>

          {availablePluginFormats.length > 0 && onPluginFormatsChange && (
            <Stack gap={6}>
              <Text size="xs" fw={600}>
                Plugin Formats
              </Text>
              <Chip.Group multiple value={pluginFormats} onChange={onPluginFormatsChange}>
                <Group gap={6}>
                  {availablePluginFormats.map((fmt) => (
                    <Chip key={fmt} value={fmt} size="xs" variant="outline" color="indigo">
                      {fmt}
                    </Chip>
                  ))}
                </Group>
              </Chip.Group>
            </Stack>
          )}

          {needsJdbc && (
            <>
              <TextInput
                size="xs"
                label="Target Dev/QA JDBC URL"
                placeholder={targetPlaceholder}
                value={creds.targetUrl}
                onChange={(e) => onUpdateCreds({ targetUrl: e.currentTarget.value })}
              />
              <Group grow>
                <TextInput
                  size="xs"
                  label="Target Username"
                  autoComplete="off"
                  value={creds.targetUser}
                  onChange={(e) => onUpdateCreds({ targetUser: e.currentTarget.value })}
                />
                <PasswordInput
                  size="xs"
                  label="Target Password or Secret Ref"
                  placeholder="Memory only or env: / file: / vault:"
                  autoComplete="new-password"
                  value={creds.targetPass}
                  onChange={(e) => onUpdateCreds({ targetPass: e.currentTarget.value })}
                />
              </Group>
              <Select
                size="xs"
                label="Target Write Mode"
                data={[
                  { value: 'APPEND', label: 'Append safely (keep existing)' },
                  { value: 'CLEAN_AND_LOAD', label: 'Clean & reload scoped tables (truncates target)' },
                ]}
                value={creds.targetLoadMode}
                onChange={(v) => onUpdateCreds({ targetLoadMode: (v as 'APPEND' | 'CLEAN_AND_LOAD') ?? 'APPEND' })}
              />
            </>
          )}
        </Stack>
      )}
    </StudioDrawer>
  );
}
