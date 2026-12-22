import { useEffect, useState } from 'react';
import { Alert, Button, Group, Paper, PasswordInput, Stack, Text, TextInput } from '@mantine/core';
import { Database } from 'lucide-react';
import { api } from '../../api';
import type { DialectType, LiveViewInfo } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { isSecretReference } from '../runs/runTargetStorage';
import { normalizeImportedViewSql } from './viewSynthesisHelpers';

interface LiveViewImportPanelProps {
  workspace: string;
  defaultJdbcUrl: string;
  dialect?: DialectType | string;
  onSelectViewSql: (sql: string) => void;
}

export function LiveViewImportPanel({ workspace, defaultJdbcUrl, dialect, onSelectViewSql }: LiveViewImportPanelProps) {
  const [jdbcUrl, setJdbcUrl] = useState(defaultJdbcUrl);
  const [dbUser, setDbUser] = useState('');
  const [dbPass, setDbPass] = useState('');
  const [schemaFilter, setSchemaFilter] = useState('');
  const [loadingViews, setLoadingViews] = useState(false);
  const [liveViews, setLiveViews] = useState<LiveViewInfo[]>([]);
  const [liveWarnings, setLiveWarnings] = useState<string[]>([]);
  const [liveError, setLiveError] = useState<string | null>(null);

  useEffect(() => {
    if (!workspace) return;
    setJdbcUrl(defaultJdbcUrl);
    setLiveViews([]);
    setLiveWarnings([]);
    setLiveError(null);
  }, [defaultJdbcUrl, workspace]);

  async function handleFetchLiveViews() {
    if (!jdbcUrl.trim()) {
      setLiveError('Enter a JDBC URL to list views from a live database.');
      return;
    }
    setLoadingViews(true);
    setLiveError(null);
    try {
      const isRef = isSecretReference(dbPass);
      const res = await api.introspectLiveViews(workspace, {
        jdbcUrl: jdbcUrl.trim(),
        username: dbUser,
        password: isRef ? undefined : dbPass,
        passwordRef: isRef ? dbPass.trim() : undefined,
        schemaFilter: schemaFilter.trim() || undefined,
        dialect,
      });
      setLiveViews(res.views);
      setLiveWarnings(res.warnings);
    } catch (e) {
      setLiveError(e instanceof Error ? e.message : String(e));
    } finally {
      setLoadingViews(false);
    }
  }

  return (
    <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
      <Stack gap="xs">
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Text size="xs" fw={700}>
            Read-Only Live DB View Introspection (Credentials stay in memory only)
          </Text>
          <Button
            size="compact-xs"
            color="indigo"
            loading={loadingViews}
            leftSection={<Database size={12} aria-hidden="true" />}
            onClick={() => void handleFetchLiveViews()}
          >
            Fetch Views
          </Button>
        </Group>
        <Group grow align="flex-end" wrap="wrap">
          <TextInput
            size="xs"
            label="JDBC URL"
            placeholder="jdbc:postgresql://host:5432/dbname"
            value={jdbcUrl}
            onChange={(e) => setJdbcUrl(e.currentTarget.value)}
          />
          <TextInput
            size="xs"
            label="Schema Filter (optional)"
            placeholder="public"
            value={schemaFilter}
            onChange={(e) => setSchemaFilter(e.currentTarget.value)}
          />
        </Group>
        <Group grow>
          <TextInput
            size="xs"
            label="Username"
            autoComplete="off"
            value={dbUser}
            onChange={(e) => setDbUser(e.currentTarget.value)}
          />
          <PasswordInput
            size="xs"
            label="Password (memory only)"
            placeholder="Memory only or env: / file: / vault:"
            autoComplete="new-password"
            value={dbPass}
            onChange={(e) => setDbPass(e.currentTarget.value)}
          />
        </Group>
        {liveError && (
          <Alert color="red" variant="light" py={6} role="alert">
            <Text size="xs">{liveError}</Text>
          </Alert>
        )}
        {liveWarnings.length > 0 && (
          <Alert color="orange" variant="light" py={6}>
            {withStableKeys(liveWarnings, (w) => w).map(({ item: w, key }) => (
              <Text key={key} size="xs">
                • {w}
              </Text>
            ))}
          </Alert>
        )}
        {liveViews.length > 0 && (
          <Stack gap={4}>
            <Text size="xs" c="dimmed">
              Select a discovered view ({liveViews.length}):
            </Text>
            <Group gap="xs" wrap="wrap">
              {liveViews.map((v) => (
                <Button
                  key={v.qualifiedName}
                  size="compact-xs"
                  variant="default"
                  disabled={!v.definitionSql}
                  onClick={() => {
                    if (!v.definitionSql) return;
                    onSelectViewSql(normalizeImportedViewSql(v.qualifiedName, v.definitionSql));
                  }}
                >
                  {v.qualifiedName}
                </Button>
              ))}
            </Group>
          </Stack>
        )}
      </Stack>
    </Paper>
  );
}
