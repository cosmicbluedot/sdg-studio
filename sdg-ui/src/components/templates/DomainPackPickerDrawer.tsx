import {
  Alert,
  Badge,
  Button,
  Center,
  Divider,
  Group,
  List,
  Loader,
  Paper,
  Stack,
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { AlertTriangle, Check, Package, Search } from 'lucide-react';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { api } from '../../api';
import type { DomainPackSummary, ProjectConfig } from '../../types';
import { StudioDrawer } from '../ui';

export interface DomainPackPickerDrawerProps {
  opened: boolean;
  workspace: string;
  canEdit: boolean;
  onClose: () => void;
  onConfigChange: (updated: ProjectConfig) => void;
  onRefreshProject?: () => Promise<void>;
}

export function DomainPackPickerDrawer({
  opened,
  workspace,
  canEdit,
  onClose,
  onConfigChange,
  onRefreshProject,
}: DomainPackPickerDrawerProps) {
  const [packs, setPacks] = useState<DomainPackSummary[]>([]);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [overwriteExisting, setOverwriteExisting] = useState(false);
  const [search, setSearch] = useState('');
  const [applyingPackId, setApplyingPackId] = useState<string | null>(null);

  const loadPacks = useCallback(async () => {
    setLoading(true);
    setLoadError(null);
    try {
      const res = await api.listPacks();
      setPacks(res.packs ?? []);
    } catch (e) {
      setLoadError(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (!opened) return;
    void loadPacks();
  }, [opened, loadPacks]);

  const filteredPacks = useMemo(() => {
    const q = search.trim().toLowerCase();
    if (!q) return packs;
    return packs.filter((p) => {
      const haystack = [p.id, p.name, p.domain, p.description, ...p.highlights, ...p.tables, ...p.holidayPresets]
        .join(' ')
        .toLowerCase();
      return haystack.includes(q);
    });
  }, [packs, search]);

  async function handleApplyPack(pack: DomainPackSummary) {
    if (!canEdit || applyingPackId) return;
    setApplyingPackId(pack.id);
    try {
      const res = await api.applyPack(workspace, {
        packId: pack.id,
        overwriteExisting,
        save: true,
      });
      if (res.saved && onRefreshProject) {
        await onRefreshProject();
      } else {
        onConfigChange(res.config);
      }
      notifications.show({
        title: `Applied ${res.packName}`,
        message: `Updated ${res.tablesUpdated} table(s), added ${res.rulesAdded} rule(s)${
          res.rulesOverwritten > 0 ? `, overwrote ${res.rulesOverwritten}` : ''
        }.`,
        color: 'teal',
      });
      onClose();
    } catch (e) {
      notifications.show({
        title: `Failed to apply ${pack.name}`,
        message: e instanceof Error ? e.message : String(e),
        color: 'red',
      });
    } finally {
      setApplyingPackId(null);
    }
  }

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="medium"
      title="Domain Packs"
      subtitle="Apply composable industry rule packs to matching tables, invariants, templates, and holiday calendars."
      icon={<Package size={16} aria-hidden="true" />}
      footer={
        <Button size="xs" variant="default" onClick={onClose}>
          Close
        </Button>
      }
    >
      <Stack gap="sm">
        <Paper withBorder p="xs" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
          <Stack gap="xs">
            <Switch
              size="xs"
              label="Overwrite existing column & table rules"
              description="Off by default: preserves custom rules and only adds missing rules."
              checked={overwriteExisting}
              disabled={!canEdit}
              onChange={(e) => setOverwriteExisting(e.currentTarget.checked)}
            />
            {packs.length > 0 && (
              <TextInput
                size="xs"
                aria-label="Filter domain packs"
                placeholder="Filter by domain, table, or rule..."
                leftSection={<Search size={13} aria-hidden="true" />}
                value={search}
                onChange={(e) => setSearch(e.currentTarget.value)}
              />
            )}
          </Stack>
        </Paper>

        {!canEdit && (
          <Alert color="gray" variant="light" py={8}>
            <Text size="xs">Read-only access: Editor or Admin role is required to apply domain packs.</Text>
          </Alert>
        )}

        {loading && (
          <Center py="lg" role="status" aria-label="Loading domain packs">
            <Loader size="sm" color="indigo" aria-hidden="true" />
          </Center>
        )}

        {loadError && (
          <Alert color="red" variant="light" icon={<AlertTriangle size={15} aria-hidden="true" />} title="Load failed">
            <Stack gap="xs">
              <Text size="xs">{loadError}</Text>
              <Group>
                <Button size="compact-xs" variant="default" onClick={() => void loadPacks()}>
                  Retry
                </Button>
              </Group>
            </Stack>
          </Alert>
        )}

        {!loading && !loadError && filteredPacks.length === 0 && (
          <Text size="xs" c="dimmed" ta="center" py="md">
            {packs.length === 0 ? 'No domain packs available.' : 'No domain packs match your filter.'}
          </Text>
        )}

        {!loading &&
          !loadError &&
          filteredPacks.map((pack) => (
            <Paper key={pack.id} withBorder p="sm" radius="md" component="section" aria-label={pack.name}>
              <Stack gap="xs">
                <Group justify="space-between" align="flex-start" wrap="nowrap" gap="sm">
                  <div style={{ minWidth: 0, flex: 1 }}>
                    <Group gap={6} wrap="wrap">
                      <Text size="sm" fw={700}>
                        {pack.name}
                      </Text>
                      <Badge size="xs" variant="light" color="indigo">
                        {pack.domain}
                      </Badge>
                      <Badge size="xs" variant="light" color="gray">
                        {pack.ruleCount} {pack.ruleCount === 1 ? 'rule' : 'rules'}
                      </Badge>
                    </Group>
                    <Text size="xs" c="dimmed" mt={4}>
                      {pack.description}
                    </Text>
                  </div>
                  <Button
                    size="xs"
                    color="indigo"
                    variant="light"
                    aria-label={`Apply Pack: ${pack.name}`}
                    leftSection={<Check size={13} aria-hidden="true" />}
                    disabled={!canEdit || (applyingPackId !== null && applyingPackId !== pack.id)}
                    loading={applyingPackId === pack.id}
                    onClick={() => void handleApplyPack(pack)}
                  >
                    Apply Pack
                  </Button>
                </Group>

                {pack.highlights.length > 0 && (
                  <List size="xs" spacing={2} c="dimmed">
                    {pack.highlights.map((h) => (
                      <List.Item key={h}>{h}</List.Item>
                    ))}
                  </List>
                )}

                {(pack.tables.length > 0 || pack.holidayPresets.length > 0) && (
                  <>
                    <Divider />
                    <Group gap={6} wrap="wrap">
                      {pack.tables.map((t) => (
                        <Badge
                          key={t}
                          size="xs"
                          variant="outline"
                          color="gray"
                          style={{ textTransform: 'none', fontFamily: 'var(--mantine-font-family-monospace)' }}
                        >
                          {t}
                        </Badge>
                      ))}
                      {pack.holidayPresets.map((preset) => (
                        <Badge key={preset} size="xs" variant="light" color="teal">
                          Calendar: {preset}
                        </Badge>
                      ))}
                    </Group>
                  </>
                )}
              </Stack>
            </Paper>
          ))}
      </Stack>
    </StudioDrawer>
  );
}
