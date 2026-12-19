import { Button, Group, Modal, MultiSelect, PasswordInput, Stack, Text, TextInput } from '@mantine/core';
import { Search } from 'lucide-react';
import type { DialectType } from '../../types';
import { TableScopePicker } from '../TableScopePicker';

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

  return (
    <Modal
      opened={opened}
      onClose={onClose}
      title={`Connect Live Database${targetDs ? ` (${targetDs})` : ''}`}
      size="xl"
    >
      <Stack gap="sm">
        <TextInput label="JDBC URL" value={dbUrl} onChange={(e) => onUrlChange(e.currentTarget.value)} />
        <Group grow>
          <TextInput label="Username" autoComplete="off" value={dbUser} onChange={(e) => onUserChange(e.currentTarget.value)} />
          <PasswordInput
            label="Password or Secret Ref"
            placeholder="Memory only, or env:SDG_DB_PASS / file: / vault: / aws-sm:"
            autoComplete="new-password"
            value={dbPass}
            onChange={(e) => onPassChange(e.currentTarget.value)}
          />
        </Group>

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

        <Group justify="space-between" mt="sm">
          <Button variant="default" loading={dbBusy} onClick={() => onAction('test')}>
            Test Connection
          </Button>
          <Group gap="xs">
            <Button variant="light" loading={dbBusy} onClick={() => onAction('introspect')}>
              {dbSelectedTables.length > 0
                ? `Introspect ${dbSelectedTables.length} Table${dbSelectedTables.length === 1 ? '' : 's'}`
                : 'Introspect All Tables'}
            </Button>
            <Button color="indigo" loading={dbBusy} onClick={() => onAction('profile')}>
              Privacy-Safe Auto-Profile
            </Button>
          </Group>
        </Group>
      </Stack>
    </Modal>
  );
}
