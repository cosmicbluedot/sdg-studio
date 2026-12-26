import {
  ActionIcon,
  Badge,
  Button,
  Group,
  Loader,
  Paper,
  Select,
  Stack,
  Table,
  Text,
  TextInput,
  Tooltip,
  UnstyledButton,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ChevronRight, Edit3, Search, Trash2 } from 'lucide-react';
import { useCallback, useEffect, useRef, useState } from 'react';
import { api } from '../../api';
import type { AdminProjectSummaryRow, PageResponse } from '../../types';
import { StudioConfirmModal, StudioDrawer } from '../ui';
import { PaginationBar } from './PaginationBar';

export { ProjectAccessDrawer, type ProjectAccessDrawerProps } from './ProjectAccessDrawer';

export interface AdminProjectsTabProps {
  active: boolean;
  refreshKey: number;
  onOpenProjectAccess: (projectName: string) => void;
  onProjectDeleted: (projectName: string) => void;
  onOpenProject: (projectName: string) => Promise<void>;
  onBackToWorkspace: () => void;
  onWorkspacesChanged: (selectName?: string) => Promise<void>;
  onSummaryChanged: () => Promise<void>;
  onProjectsLoaded?: (items: AdminProjectSummaryRow[]) => void;
}

export function AdminProjectsTab({
  active,
  refreshKey,
  onOpenProjectAccess,
  onProjectDeleted,
  onOpenProject,
  onBackToWorkspace,
  onWorkspacesChanged,
  onSummaryChanged,
  onProjectsLoaded,
}: AdminProjectsTabProps) {
  const [projQuery, setProjQuery] = useState('');
  const [projDialect, setProjDialect] = useState('ALL');
  const [projPageIdx, setProjPageIdx] = useState(0);
  const [projPage, setProjPage] = useState<PageResponse<AdminProjectSummaryRow> | null>(null);
  const [loadingProjects, setLoadingProjects] = useState(false);

  const [renameTarget, setRenameTarget] = useState<string | null>(null);
  const [renameNewName, setRenameNewName] = useState('');
  const [renaming, setRenaming] = useState(false);
  const [deleteTarget, setDeleteTarget] = useState<string | null>(null);
  const [deleting, setDeleting] = useState(false);

  const reqSeqRef = useRef(0);
  const onProjectsLoadedRef = useRef(onProjectsLoaded);
  onProjectsLoadedRef.current = onProjectsLoaded;

  const loadProjectsPage = useCallback(
    async (p: number) => {
      const seq = ++reqSeqRef.current;
      setLoadingProjects(true);
      try {
        const res = await api.listAdminProjectsPage({ q: projQuery, dialect: projDialect, page: p, size: 10 });
        if (seq !== reqSeqRef.current) return;
        setProjPage(res);
        if (res.page !== p) setProjPageIdx(res.page);
        onProjectsLoadedRef.current?.(res.items);
      } catch (e) {
        if (seq !== reqSeqRef.current) return;
        notifications.show({ title: 'Failed loading projects', message: String(e), color: 'red' });
      } finally {
        if (seq === reqSeqRef.current) setLoadingProjects(false);
      }
    },
    [projQuery, projDialect]
  );

  useEffect(() => {
    if (!active || refreshKey < 0) return;
    void loadProjectsPage(projPageIdx);
  }, [active, refreshKey, projPageIdx, loadProjectsPage]);

  async function handleRenameSubmit() {
    if (!renameTarget || !renameNewName.trim()) return;
    setRenaming(true);
    try {
      const renamed = await api.renameWorkspace(renameTarget, renameNewName.trim());
      notifications.show({
        title: 'Project renamed',
        message: `"${renameTarget}" → "${renamed.name}"`,
        color: 'teal',
      });
      setRenameTarget(null);
      await loadProjectsPage(projPageIdx);
      await onWorkspacesChanged(renamed.name);
    } catch (e) {
      notifications.show({ title: 'Rename failed', message: String(e), color: 'red' });
    } finally {
      setRenaming(false);
    }
  }

  async function handleConfirmDeleteProject() {
    if (!deleteTarget) return;
    setDeleting(true);
    try {
      await api.deleteWorkspace(deleteTarget);
      onProjectDeleted(deleteTarget);
      notifications.show({ title: 'Project deleted', message: deleteTarget, color: 'gray' });
      setDeleteTarget(null);
      await onSummaryChanged();
      await loadProjectsPage(projPageIdx);
      await onWorkspacesChanged();
    } catch (e) {
      notifications.show({ title: 'Delete failed', message: String(e), color: 'red' });
    } finally {
      setDeleting(false);
    }
  }

  return (
    <>
      <Stack gap="sm">
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Group gap="xs" wrap="wrap" style={{ flex: 1 }}>
            <TextInput
              size="xs"
              w={260}
              leftSection={<Search size={13} />}
              placeholder="Search projects..."
              value={projQuery}
              onChange={(e) => {
                setProjQuery(e.currentTarget.value);
                setProjPageIdx(0);
              }}
            />
            <Select
              size="xs"
              w={150}
              aria-label="Filter projects by dialect"
              value={projDialect}
              onChange={(v) => {
                setProjDialect(v ?? 'ALL');
                setProjPageIdx(0);
              }}
              data={[
                { value: 'ALL', label: 'All Dialects' },
                { value: 'POSTGRESQL', label: 'PostgreSQL' },
                { value: 'SQL_SERVER', label: 'SQL Server' },
                { value: 'DB2_ZOS', label: 'DB2 z/OS' },
                { value: 'DB2_LUW', label: 'DB2 LUW' },
                { value: 'MYSQL', label: 'MySQL' },
                { value: 'ORACLE', label: 'Oracle' },
              ]}
            />
          </Group>
          <Text size="xs" c="dimmed">
            Click any row or <strong>Access</strong> to manage teams &amp; users
          </Text>
        </Group>

        {loadingProjects && !projPage ? (
          <Group justify="center" py="lg" mih={240}>
            <Loader size="sm" />
          </Group>
        ) : (
          <Paper
            withBorder
            radius="md"
            mih={240}
            style={{ overflow: 'hidden', opacity: loadingProjects ? 0.6 : 1, transition: 'opacity 120ms' }}
          >
            <section
              // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
              tabIndex={0}
              aria-label="Projects directory"
              className="sdg-table-region"
            >
              <Table fz="xs" highlightOnHover className="sdg-fixed-table" style={{ minWidth: 820 }}>
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th scope="col">Project</Table.Th>
                    <Table.Th scope="col" w={104}>
                      Dialect
                    </Table.Th>
                    <Table.Th scope="col" w={62}>
                      Version
                    </Table.Th>
                    <Table.Th scope="col" w={175}>
                      Access Summary
                    </Table.Th>
                    <Table.Th scope="col" ta="right" w={276}>
                      Actions
                    </Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {(projPage?.items ?? []).length === 0 ? (
                    <Table.Tr>
                      <Table.Td colSpan={5} ta="center" c="dimmed" py="md">
                        No matching projects.
                      </Table.Td>
                    </Table.Tr>
                  ) : (
                    (projPage?.items ?? []).map((p) => {
                      const parts: string[] = [];
                      if (p.teamCount > 0) parts.push(`${p.teamCount} ${p.teamCount === 1 ? 'team' : 'teams'}`);
                      if (p.userCount > 0) parts.push(`${p.userCount} ${p.userCount === 1 ? 'user' : 'users'}`);
                      const accessText = parts.length > 0 ? parts.join(' · ') : 'Private (APP_ADMIN only)';

                      return (
                        <Table.Tr key={p.name}>
                          <Table.Td>
                            <UnstyledButton
                              type="button"
                              onClick={() => onOpenProjectAccess(p.name)}
                              style={{ width: '100%', textAlign: 'left' }}
                            >
                              <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                                <Text size="xs" fw={700} ff="monospace" truncate>
                                  {p.name}
                                </Text>
                                {p.sample && (
                                  <Badge size="xs" color="gray" variant="light" style={{ flexShrink: 0 }}>
                                    Sample
                                  </Badge>
                                )}
                              </Group>
                            </UnstyledButton>
                          </Table.Td>
                          <Table.Td c="dimmed">{p.dialect}</Table.Td>
                          <Table.Td>
                            <Badge size="xs" variant="light" color="indigo">
                              v{p.version}
                            </Badge>
                          </Table.Td>
                          <Table.Td>
                            <Badge
                              size="xs"
                              variant={p.memberCount > 0 ? 'outline' : 'light'}
                              color={p.memberCount > 0 ? 'indigo' : 'gray'}
                              tt="none"
                            >
                              {accessText}
                            </Badge>
                          </Table.Td>
                          <Table.Td ta="right">
                            <Group gap={4} justify="flex-end" wrap="nowrap">
                              <Button
                                size="compact-xs"
                                variant="light"
                                color="indigo"
                                px={6}
                                style={{ flexShrink: 0 }}
                                rightSection={<ChevronRight size={11} aria-hidden="true" />}
                                onClick={() => onOpenProjectAccess(p.name)}
                              >
                                Access
                              </Button>
                              <Button
                                size="compact-xs"
                                variant="default"
                                px={6}
                                style={{ flexShrink: 0 }}
                                leftSection={<Edit3 size={11} aria-hidden="true" />}
                                onClick={() => {
                                  setRenameTarget(p.name);
                                  setRenameNewName(p.name);
                                }}
                              >
                                Rename
                              </Button>
                              <Button
                                size="compact-xs"
                                variant="subtle"
                                px={6}
                                style={{ flexShrink: 0 }}
                                onClick={async () => {
                                  await onOpenProject(p.name);
                                  onBackToWorkspace();
                                }}
                              >
                                Open
                              </Button>
                              <Tooltip label="Delete project">
                                <ActionIcon
                                  className="sdg-danger-hover"
                                  size="sm"
                                  variant="subtle"
                                  color="gray"
                                  aria-label={`Delete project ${p.name}`}
                                  onClick={() => setDeleteTarget(p.name)}
                                >
                                  <Trash2 size={13} aria-hidden="true" />
                                </ActionIcon>
                              </Tooltip>
                            </Group>
                          </Table.Td>
                        </Table.Tr>
                      );
                    })
                  )}
                </Table.Tbody>
              </Table>
            </section>
            {projPage && (
              <PaginationBar
                anchored
                page={projPage.page}
                totalPages={projPage.totalPages}
                totalElements={projPage.totalElements}
                size={projPage.size}
                onChange={setProjPageIdx}
              />
            )}
          </Paper>
        )}
      </Stack>

      <StudioDrawer
        opened={renameTarget !== null}
        onClose={() => setRenameTarget(null)}
        tier="narrow"
        title={`Rename Project — ${renameTarget ?? ''}`}
        footer={
          <>
            <Button size="xs" variant="default" onClick={() => setRenameTarget(null)}>
              Cancel
            </Button>
            <Button
              size="xs"
              loading={renaming}
              disabled={!renameNewName.trim() || renameNewName.trim() === renameTarget}
              onClick={() => void handleRenameSubmit()}
            >
              Rename Project
            </Button>
          </>
        }
      >
        <Stack gap="sm">
          <TextInput
            size="xs"
            label="New Project Name"
            value={renameNewName}
            onChange={(e) => setRenameNewName(e.currentTarget.value)}
            placeholder="my-renamed-project"
          />
        </Stack>
      </StudioDrawer>

      <StudioConfirmModal
        opened={deleteTarget !== null}
        onClose={() => setDeleteTarget(null)}
        onConfirm={handleConfirmDeleteProject}
        title="Delete Project?"
        description={
          <Text size="xs" c="dimmed">
            Permanently delete project <strong>{deleteTarget}</strong> and all its revisions, memberships, and run
            artifacts?
          </Text>
        }
        confirmLabel="Delete Project"
        confirmColor="red"
        loading={deleting}
      />
    </>
  );
}
