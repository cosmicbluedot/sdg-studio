import { Badge, Button, Group, MultiSelect, PasswordInput, Stack, Text, TextInput, Tooltip } from '@mantine/core';
import { Database, KeyRound, Search } from 'lucide-react';
import { useEffect, useState } from 'react';
import { useSecretProvidersQuery } from '../../hooks/useProjectQueries';
import type { DialectType } from '../../types';
import { TableScopePicker } from '../TableScopePicker';
import { StudioDrawer } from '../ui';

interface LiveDbConnectModalProps {
  opened: boolean;
  targetDs?: string;
  dbUrl: string;
  dbUser: string;
  dbPass: string;
  dbSchemas: string;
  dbDiscoveredSchemas: string[];
  dbDiscoveredTables: string[];
  dbSelectedTables: string[];
  dbDiscovering: boolean;
  dbBusy: boolean;
  dialect?: DialectType;
  onClose: () => void;
  onUrlChange: (val: string) => void;
  onUserChange: (val: string) => void;
  onPassChange: (val: string) => void;
  onSchemasChange: (val: string) => void;
  onClearDiscoveredTables: () => void;
  onSelectedTablesChange: (vals: string[]) => void;
  onDiscoverSchemas: () => void;
  onDiscoverTables: () => Promise<void>;
  onAction: (action: 'test' | 'introspect' | 'profile') => void;
}

export function LiveDbConnectModal({
  opened,
  targetDs,
  dbUrl,
  dbUser,
  dbPass,
  dbSchemas,
  dbDiscoveredSchemas,
  dbDiscoveredTables,
  dbSelectedTables,
  dbDiscovering,
  dbBusy,
  dialect,
  onClose,
  onUrlChange,
  onUserChange,
  onPassChange,
  onSchemasChange,
  onClearDiscoveredTables,
  onSelectedTablesChange,
  onDiscoverSchemas,
  onDiscoverTables,
  onAction,
}: LiveDbConnectModalProps) {
  const parsedSchemas = dbSchemas
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
  const { data: secretProviders } = useSecretProvidersQuery(opened);
  const [activeAction, setActiveAction] = useState<'test' | 'introspect' | 'profile' | null>(null);

  useEffect(() => {
    if (!dbBusy) {
      setActiveAction(null);
    }
  }, [dbBusy]);

  function triggerAction(action: 'test' | 'introspect' | 'profile') {
    setActiveAction(action);
    onAction(action);
  }

  const missingUrl = !dbUrl.trim();

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="medium"
      title={`Connect Live Database${targetDs ? ` (${targetDs})` : ''}`}
      icon={<Database size={16} aria-hidden="true" />}
      footer={
        <Group justify="space-between" w="100%" wrap="wrap" gap="xs">
          <Button
            size="xs"
            variant="default"
            loading={dbBusy && activeAction === 'test'}
            disabled={missingUrl || (dbBusy && activeAction !== 'test')}
            onClick={() => triggerAction('test')}
          >
            Test Connection
          </Button>
          <Group gap="xs">
            <Button
              size="xs"
              variant="light"
              loading={dbBusy && activeAction === 'introspect'}
              disabled={missingUrl || (dbBusy && activeAction !== 'introspect')}
              onClick={() => triggerAction('introspect')}
            >
              {dbSelectedTables.length > 0
                ? `Introspect ${dbSelectedTables.length} Table${dbSelectedTables.length === 1 ? '' : 's'}`
                : 'Introspect All Tables'}
            </Button>
            <Button
              size="xs"
              color="indigo"
              loading={dbBusy && activeAction === 'profile'}
              disabled={missingUrl || (dbBusy && activeAction !== 'profile')}
              onClick={() => triggerAction('profile')}
            >
              Privacy-Safe Auto-Profile
            </Button>
          </Group>
        </Group>
      }
    >
      <Stack gap="sm">
        <TextInput label="JDBC URL" value={dbUrl} onChange={(e) => onUrlChange(e.currentTarget.value)} />
        <Group grow align="flex-start">
          <TextInput
            label="Username"
            autoComplete="off"
            value={dbUser}
            onChange={(e) => onUserChange(e.currentTarget.value)}
          />
          <PasswordInput
            label="Password or Secret Ref"
            placeholder="Memory only, or env:SDG_DB_PASS / file: / vault: / aws-sm:"
            autoComplete="new-password"
            value={dbPass}
            onChange={(e) => onPassChange(e.currentTarget.value)}
          />
        </Group>
        {secretProviders && (secretProviders.examples?.length ?? 0) > 0 && (
          <Group gap={6} wrap="wrap" align="center">
            <Group gap={4}>
              <KeyRound size={11} opacity={0.65} />
              <Text size="11px" c="dimmed">
                Server secret refs:
              </Text>
            </Group>
            {(secretProviders.examples ?? []).map((ex) => (
              <Tooltip key={ex} label="Click to use as server-side secret reference (resolved on backend)" withArrow>
                <Badge
                  size="xs"
                  variant="light"
                  color="indigo"
                  style={{
                    cursor: 'pointer',
                    textTransform: 'none',
                    fontFamily: 'var(--mantine-font-family-monospace)',
                  }}
                  onClick={() => onPassChange(ex)}
                >
                  {ex}
                </Badge>
              </Tooltip>
            ))}
          </Group>
        )}

        <Stack gap={6}>
          <Group justify="space-between" align="flex-end">
            <Text size="sm" fw={500}>
              Schema Filter
            </Text>
            <Button
              size="compact-xs"
              variant="subtle"
              leftSection={<Search size={12} />}
              loading={dbDiscovering}
              disabled={!dbUrl.trim()}
              onClick={onDiscoverSchemas}
            >
              Discover Schemas
            </Button>
          </Group>
          {dbDiscoveredSchemas.length > 0 ? (
            <MultiSelect
              searchable
              clearable
              placeholder="Pick one or more schemas (leave empty for all)"
              data={Array.from(new Set([...dbDiscoveredSchemas, ...parsedSchemas]))}
              value={parsedSchemas}
              onChange={(vals) => {
                onSchemasChange(vals.join(', '));
                onClearDiscoveredTables();
              }}
            />
          ) : (
            <TextInput
              placeholder="CORE, BILLING (or click Discover Schemas)"
              value={dbSchemas}
              onChange={(e) => onSchemasChange(e.currentTarget.value)}
            />
          )}
        </Stack>

        <TableScopePicker
          discoveredTables={dbDiscoveredTables}
          selectedTables={dbSelectedTables}
          onChange={onSelectedTablesChange}
          onDiscoverTables={onDiscoverTables}
          discovering={dbDiscovering}
          jdbcUrl={dbUrl}
          username={dbUser}
          password={dbPass}
          dialect={dialect}
          schemas={parsedSchemas}
        />
      </Stack>
    </StudioDrawer>
  );
}
