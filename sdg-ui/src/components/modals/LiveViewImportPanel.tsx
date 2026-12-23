import { useEffect, useMemo, useState } from 'react';
import {
  Alert,
  Badge,
  Button,
  Group,
  Paper,
  PasswordInput,
  ScrollArea,
  Select,
  Stack,
  Text,
  TextInput,
} from '@mantine/core';
import { Check, Database, Search } from 'lucide-react';
import { api } from '../../api';
import type { DataSourceConfig, DialectType, LiveViewInfo } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { isSecretReference } from '../runs/runTargetStorage';
import { normalizeImportedViewSql } from './viewSynthesisHelpers';

const VIEW_LIST_PAGE_SIZE = 50;

interface LiveViewImportPanelProps {
  workspace: string;
  dataSources: DataSourceConfig[];
  defaultJdbcUrl: string;
  dialect?: DialectType | string;
  selectedViewName?: string | null;
  onSelectViewSql: (qualifiedName: string, sql: string) => void;
}

export function LiveViewImportPanel({
  workspace,
  dataSources,
  defaultJdbcUrl,
  dialect,
  selectedViewName,
  onSelectViewSql,
}: LiveViewImportPanelProps) {
  const dsWithUrl = useMemo(() => dataSources.filter((d) => Boolean(d.jdbcUrl)), [dataSources]);
  const [presetId, setPresetId] = useState<string>(() => (dsWithUrl[0]?.id ? dsWithUrl[0].id : 'custom'));
  const [jdbcUrl, setJdbcUrl] = useState(defaultJdbcUrl);
  const [selectedDialect, setSelectedDialect] = useState<DialectType | string | undefined>(dialect);
  const [dbUser, setDbUser] = useState('');
  const [dbPass, setDbPass] = useState('');
  const [schemaFilter, setSchemaFilter] = useState('');
  const [viewFilter, setViewFilter] = useState('');
  const [visibleLimit, setVisibleLimit] = useState(VIEW_LIST_PAGE_SIZE);
  const [loadingViews, setLoadingViews] = useState(false);
  const [hasFetched, setHasFetched] = useState(false);
  const [liveViews, setLiveViews] = useState<LiveViewInfo[]>([]);
  const [liveWarnings, setLiveWarnings] = useState<string[]>([]);
  const [liveError, setLiveError] = useState<string | null>(null);

  useEffect(() => {
    if (!workspace) return;
    setPresetId(dsWithUrl[0]?.id ?? 'custom');
    setJdbcUrl(defaultJdbcUrl);
    setSelectedDialect(dialect);
    setLiveViews([]);
    setLiveWarnings([]);
    setLiveError(null);
    setHasFetched(false);
    setViewFilter('');
    setVisibleLimit(VIEW_LIST_PAGE_SIZE);
  }, [defaultJdbcUrl, dialect, dsWithUrl, workspace]);

  function handlePresetChange(nextId: string | null) {
    const id = nextId ?? 'custom';
    setPresetId(id);
    if (id !== 'custom') {
      const ds = dsWithUrl.find((d) => d.id === id);
      if (ds?.jdbcUrl) {
        setJdbcUrl(ds.jdbcUrl);
        setSelectedDialect(ds.dialect);
      }
    }
  }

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
        dialect: selectedDialect,
      });
      setLiveViews(res.views);
      setLiveWarnings(res.warnings);
      setHasFetched(true);
      setVisibleLimit(VIEW_LIST_PAGE_SIZE);
    } catch (e) {
      setLiveError(e instanceof Error ? e.message : String(e));
    } finally {
      setLoadingViews(false);
    }
  }

  const filteredViews = useMemo(() => {
    const q = viewFilter.trim().toLowerCase();
    if (!q) return liveViews;
    return liveViews.filter(
      (v) =>
        v.qualifiedName.toLowerCase().includes(q) ||
        v.name.toLowerCase().includes(q) ||
        (v.schema ?? '').toLowerCase().includes(q)
    );
  }, [liveViews, viewFilter]);

  return (
    <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
      <Stack gap="xs">
        <Group justify="space-between" wrap="wrap" gap="xs">
          <div>
            <Text size="xs" fw={700}>
              Step 1: Connect to Database (Read-Only View Catalog)
            </Text>
            <Text size="11px" c="dimmed">
              Queries <code>INFORMATION_SCHEMA.VIEWS</code> only — credentials stay in memory and zero table rows are
              read.
            </Text>
          </div>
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

        {dsWithUrl.length > 0 && (
          <Select
            size="xs"
            label="Data Source Preset"
            value={presetId}
            onChange={handlePresetChange}
            data={[
              ...dsWithUrl.map((d) => ({ value: d.id, label: `${d.name || d.id} (${d.jdbcUrl})` })),
              { value: 'custom', label: 'Custom JDBC URL...' },
            ]}
          />
        )}

        <Group grow align="flex-end" wrap="wrap">
          <TextInput
            size="xs"
            label="JDBC URL"
            placeholder="jdbc:postgresql://host:5432/dbname"
            value={jdbcUrl}
            onChange={(e) => {
              setJdbcUrl(e.currentTarget.value);
              setPresetId('custom');
            }}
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

        <div aria-live="polite">
          {hasFetched && liveViews.length === 0 && !liveError && (
            <Text size="xs" c="dimmed">
              No views were found for the current schema filter. Try clearing the schema filter or switching databases.
            </Text>
          )}
          {liveViews.length > 0 && (
            <Stack gap={6} mt={4}>
              <Group justify="space-between" align="center" wrap="wrap" gap="xs">
                <Group gap={6}>
                  <Text size="xs" fw={700}>
                    Step 2: Pick a Discovered View
                  </Text>
                  <Badge size="xs" variant="light" color="indigo">
                    {filteredViews.length.toLocaleString()}
                    {filteredViews.length !== liveViews.length ? ` / ${liveViews.length.toLocaleString()}` : ''} views
                  </Badge>
                </Group>
                <TextInput
                  size="xs"
                  w={220}
                  aria-label="Filter discovered views"
                  placeholder="Filter views by name..."
                  leftSection={<Search size={12} aria-hidden="true" />}
                  value={viewFilter}
                  onChange={(e) => {
                    setViewFilter(e.currentTarget.value);
                    setVisibleLimit(VIEW_LIST_PAGE_SIZE);
                  }}
                />
              </Group>

              <ScrollArea
                h={Math.min(220, Math.max(72, filteredViews.length * 36 + 10))}
                offsetScrollbars
                type="auto"
                style={{
                  border: '1px solid var(--sdg-border)',
                  borderRadius: 8,
                  background: 'var(--sdg-surface-bg)',
                }}
              >
                <Stack gap={0} p={4}>
                  {filteredViews.length === 0 ? (
                    <Text size="xs" c="dimmed" ta="center" py="sm">
                      No views match "{viewFilter}".
                    </Text>
                  ) : (
                    <>
                      {filteredViews.slice(0, visibleLimit).map((v) => {
                        const isSelected = selectedViewName === v.qualifiedName;
                        return (
                          <Group
                            key={v.qualifiedName}
                            justify="space-between"
                            wrap="nowrap"
                            px={8}
                            py={5}
                            style={{
                              borderRadius: 6,
                              background: isSelected ? 'var(--mantine-color-indigo-light)' : undefined,
                            }}
                          >
                            <Text size="xs" ff="monospace" fw={isSelected ? 700 : 500} truncate style={{ minWidth: 0 }}>
                              {v.qualifiedName}
                            </Text>
                            <Button
                              size="compact-xs"
                              variant={isSelected ? 'filled' : 'default'}
                              color={isSelected ? 'indigo' : undefined}
                              disabled={!v.definitionSql}
                              aria-label={isSelected ? `Loaded ${v.qualifiedName}` : `Use view ${v.qualifiedName}`}
                              leftSection={isSelected ? <Check size={11} aria-hidden="true" /> : undefined}
                              onClick={() => {
                                if (!v.definitionSql) return;
                                onSelectViewSql(
                                  v.qualifiedName,
                                  normalizeImportedViewSql(v.qualifiedName, v.definitionSql)
                                );
                              }}
                              style={{ flexShrink: 0 }}
                            >
                              {isSelected ? 'Loaded' : v.definitionSql ? 'Use View' : 'No SQL'}
                            </Button>
                          </Group>
                        );
                      })}
                      {filteredViews.length > visibleLimit && (
                        <Button
                          size="compact-xs"
                          variant="subtle"
                          mt={4}
                          onClick={() => setVisibleLimit((n) => n + VIEW_LIST_PAGE_SIZE)}
                        >
                          Show {Math.min(VIEW_LIST_PAGE_SIZE, filteredViews.length - visibleLimit)} more (
                          {(filteredViews.length - visibleLimit).toLocaleString()} remaining)
                        </Button>
                      )}
                    </>
                  )}
                </Stack>
              </ScrollArea>
            </Stack>
          )}
        </div>
      </Stack>
    </Paper>
  );
}
