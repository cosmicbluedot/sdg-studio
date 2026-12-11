import { useEffect, useState } from 'react';
import {
  ActionIcon,
  Alert,
  Autocomplete,
  Badge,
  Button,
  Card,
  Code,
  Group,
  Loader,
  Paper,
  ScrollArea,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Table,
  Text,
  TextInput,
  Title,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Copy, Edit3, Plus, ShieldCheck, Trash2, Users } from 'lucide-react';
import { api } from '../api';
import type {
  AdminUserRecord,
  AuditEvent,
  MembershipRecord,
  ProjectRole,
  RoleCapabilityRow,
  TeamRecord,
} from '../types';
import { roleBadgeColor } from './modals/AccessControlModal';

interface ProjectSettingsViewProps {
  workspace: string;
  myRole: string;
  canManage: boolean;
  canCreateProject: boolean;
  allowProjectDelete: boolean;
  onRenamed: (newName: string) => Promise<void>;
  onCloned: (clonedName: string) => Promise<void>;
  onRequestDelete: () => void;
}

const ROLE_OPTIONS: { value: ProjectRole; label: string }[] = [
  { value: 'PROJECT_ADMIN', label: 'PROJECT_ADMIN — Full project & RBAC owner' },
  { value: 'EDITOR', label: 'EDITOR — Edit rules, schemas & PII policies' },
  { value: 'RUNNER', label: 'RUNNER — Run jobs & Copy/Mask (PII locked)' },
  { value: 'VIEWER', label: 'VIEWER — Read-only inspection' },
];

const KNOWN_GROUPS = ['sdg-project-leads', 'sdg-editors', 'sdg-qa-runners', 'sdg-auditors'];

export function ProjectSettingsView({
  workspace,
  myRole,
  canManage,
  canCreateProject,
  allowProjectDelete,
  onRenamed,
  onCloned,
  onRequestDelete,
}: ProjectSettingsViewProps) {
  const [loading, setLoading] = useState(true);
  const [memberships, setMemberships] = useState<MembershipRecord[]>([]);
  const [roleCapabilities, setRoleCapabilities] = useState<RoleCapabilityRow[]>([]);
  const [users, setUsers] = useState<AdminUserRecord[]>([]);
  const [teams, setTeams] = useState<TeamRecord[]>([]);
  const [auditEvents, setAuditEvents] = useState<AuditEvent[]>([]);

  // Rename / Clone state
  const [renameValue, setRenameValue] = useState(workspace);
  const [renaming, setRenaming] = useState(false);
  const [cloneValue, setCloneValue] = useState(`${workspace}-copy`);
  const [cloning, setCloning] = useState(false);

  // Grant membership state
  const [principalType, setPrincipalType] = useState<'USER' | 'GROUP'>('USER');
  const [principalId, setPrincipalId] = useState('');
  const [grantRole, setGrantRole] = useState<ProjectRole>('EDITOR');
  const [savingMember, setSavingMember] = useState(false);

  async function loadAll() {
    setLoading(true);
    try {
      const [mRes, uRes, tRes, aRes] = await Promise.all([
        api.listMemberships(workspace),
        canManage ? api.listUsers().catch(() => []) : Promise.resolve([]),
        canManage ? api.listTeams().catch(() => []) : Promise.resolve([]),
        canManage ? api.listWorkspaceAudit(workspace, 40).catch(() => []) : Promise.resolve([]),
      ]);
      setMemberships(mRes.memberships);
      setRoleCapabilities(mRes.roleCapabilities ?? []);
      setUsers(uRes);
      setTeams(tRes);
      setAuditEvents(aRes);
    } catch (e) {
      notifications.show({ title: 'Load failed', message: String(e), color: 'red' });
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    setRenameValue(workspace);
    setCloneValue(`${workspace}-copy`);
    void loadAll();
  }, [workspace, canManage]);

  async function handleRename() {
    if (!renameValue.trim() || renameValue.trim() === workspace) return;
    setRenaming(true);
    try {
      const res = await api.renameWorkspace(workspace, renameValue.trim());
      notifications.show({
        title: 'Project renamed',
        message: `"${workspace}" is now "${res.name}"`,
        color: 'teal',
      });
      await onRenamed(res.name);
    } catch (e) {
      notifications.show({ title: 'Rename failed', message: String(e), color: 'red' });
    } finally {
      setRenaming(false);
    }
  }

  async function handleClone() {
    if (!cloneValue.trim()) return;
    setCloning(true);
    try {
      const res = await api.cloneWorkspace(workspace, cloneValue.trim());
      notifications.show({
        title: 'Project cloned',
        message: `Created "${res.name}" from "${workspace}"`,
        color: 'teal',
      });
      await onCloned(res.name);
    } catch (e) {
      notifications.show({ title: 'Clone failed', message: String(e), color: 'red' });
    } finally {
      setCloning(false);
    }
  }

  async function handleGrantMembership() {
    if (!principalId.trim()) return;
    setSavingMember(true);
    try {
      await api.grantMembership(workspace, {
        principalType,
        principalId: principalId.trim(),
        role: grantRole,
      });
      setPrincipalId('');
      notifications.show({
        title: 'Access updated',
        message: `Granted ${grantRole} to ${principalType} "${principalId.trim()}"`,
        color: 'teal',
      });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Grant failed', message: String(e), color: 'red' });
    } finally {
      setSavingMember(false);
    }
  }

  async function handleChangeRole(m: MembershipRecord, nextRole: ProjectRole) {
    try {
      await api.grantMembership(workspace, {
        principalType: m.principalType,
        principalId: m.principalId,
        role: nextRole,
      });
      notifications.show({
        title: 'Role updated',
        message: `${m.principalId} is now ${nextRole}`,
        color: 'teal',
      });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Role update failed', message: String(e), color: 'red' });
    }
  }

  async function handleRevoke(membershipId: string) {
    try {
      await api.revokeMembership(workspace, membershipId);
      notifications.show({ title: 'Access revoked', message: 'Removed project membership.', color: 'gray' });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Revoke failed', message: String(e), color: 'red' });
    }
  }

  const userSuggestions = Array.from(new Set(users.map((u) => u.email)));

  return (
    <Stack gap="lg">
      {/* Header & General Actions (Rename / Clone) */}
      <Card withBorder shadow="xs" padding="md">
        <Stack gap="md">
          <Group justify="space-between" align="flex-start" wrap="wrap">
            <div>
              <Group gap="xs">
                <Title order={4}>Project Settings &amp; Access — {workspace}</Title>
                <Badge size="xs" variant="light" color={roleBadgeColor(myRole)}>
                  {myRole}
                </Badge>
              </Group>
              <Text size="xs" c="dimmed" mt={2}>
                Manage project members (individual users &amp; OIDC/Entra/Keycloak groups), rename or clone the project, and review compliance audit events.
              </Text>
            </div>
          </Group>

          <SimpleGrid cols={{ base: 1, md: 2 }} spacing="md">
            {canManage && (
              <Paper withBorder p="sm" radius="md">
                <Stack gap="xs">
                  <Group gap={6}>
                    <Edit3 size={14} />
                    <Text size="xs" fw={700}>
                      Rename Project
                    </Text>
                  </Group>
                  <Text size="xs" c="dimmed">
                    Updates project ID across all metadata tables (files, revisions, memberships, runs, and API tokens) transactionally.
                  </Text>
                  <Group gap="xs" align="flex-end">
                    <TextInput
                      size="xs"
                      style={{ flex: 1 }}
                      value={renameValue}
                      onChange={(e) => setRenameValue(e.currentTarget.value)}
                      placeholder="new-project-name"
                    />
                    <Button
                      size="xs"
                      variant="light"
                      loading={renaming}
                      disabled={!renameValue.trim() || renameValue.trim() === workspace}
                      onClick={handleRename}
                    >
                      Rename
                    </Button>
                  </Group>
                </Stack>
              </Paper>
            )}

            {canCreateProject && (
              <Paper withBorder p="sm" radius="md">
                <Stack gap="xs">
                  <Group gap={6}>
                    <Copy size={14} />
                    <Text size="xs" fw={700}>
                      Clone Project
                    </Text>
                  </Group>
                  <Text size="xs" c="dimmed">
                    Creates a new private copy of this project&apos;s YAML, DDLs, and CSVs with you as its PROJECT_ADMIN.
                  </Text>
                  <Group gap="xs" align="flex-end">
                    <TextInput
                      size="xs"
                      style={{ flex: 1 }}
                      value={cloneValue}
                      onChange={(e) => setCloneValue(e.currentTarget.value)}
                      placeholder={`${workspace}-copy`}
                    />
                    <Button
                      size="xs"
                      color="teal"
                      variant="light"
                      loading={cloning}
                      disabled={!cloneValue.trim()}
                      onClick={handleClone}
                    >
                      Clone Project
                    </Button>
                  </Group>
                </Stack>
              </Paper>
            )}
          </SimpleGrid>
        </Stack>
      </Card>

      {/* Project Members & RBAC */}
      <Card withBorder shadow="xs" padding="md">
        <Stack gap="sm">
          <Group justify="space-between" wrap="wrap">
            <Group gap="xs">
              <Users size={16} />
              <Title order={5}>Project Members &amp; Groups ({memberships.length})</Title>
            </Group>
            <Text size="xs" c="dimmed">
              PROJECT_ADMIN can add/remove users &amp; groups — including appointing additional co-PROJECT_ADMINs.
            </Text>
          </Group>

          {canManage && (
            <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
              <Group align="flex-end" gap="xs" wrap="wrap">
                <Stack gap={4}>
                  <Text size="xs" fw={500}>
                    Principal
                  </Text>
                  <SegmentedControl
                    size="xs"
                    value={principalType}
                    onChange={(v) => {
                      setPrincipalType(v as 'USER' | 'GROUP');
                      setPrincipalId('');
                    }}
                    data={[
                      { value: 'USER', label: 'User Email' },
                      { value: 'GROUP', label: 'Team / Group' },
                    ]}
                  />
                </Stack>
                <Autocomplete
                  size="xs"
                  label={principalType === 'USER' ? 'User Email (pick existing or type any email)' : 'SDG Team or Entra/OIDC Group'}
                  placeholder={principalType === 'USER' ? 'e.g. qa@sdg.local or alice@company.com' : 'Pick an SDG team or type group name'}
                  style={{ flex: 1, minWidth: 230 }}
                  data={
                    principalType === 'USER'
                      ? userSuggestions
                      : Array.from(new Set([...teams.map((t) => t.teamName), ...KNOWN_GROUPS]))
                  }
                  value={principalId}
                  onChange={setPrincipalId}
                />
                <Select
                  size="xs"
                  label="Project Role"
                  w={260}
                  data={ROLE_OPTIONS}
                  value={grantRole}
                  onChange={(v) => setGrantRole((v as ProjectRole) ?? 'EDITOR')}
                />
                <Button
                  size="xs"
                  leftSection={<Plus size={13} />}
                  loading={savingMember}
                  disabled={!principalId.trim()}
                  onClick={handleGrantMembership}
                >
                  Grant Access
                </Button>
              </Group>
            </Paper>
          )}

          {loading ? (
            <Group justify="center" py="md">
              <Loader size="sm" />
            </Group>
          ) : memberships.length === 0 ? (
            <Alert color="gray" variant="light">
              <Text size="xs">
                No explicit user or group memberships yet. Only Platform Admins (<Code fz="11px">APP_ADMIN</Code>) can see this project until you grant access above.
              </Text>
            </Alert>
          ) : (
            <Table fz="xs" highlightOnHover withTableBorder>
              <Table.Thead>
                <Table.Tr>
                  <Table.Th w={90}>Type</Table.Th>
                  <Table.Th>Principal</Table.Th>
                  <Table.Th w={220}>Role</Table.Th>
                  <Table.Th>Granted By</Table.Th>
                  {canManage && <Table.Th w={60} />}
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {memberships.map((m) => (
                  <Table.Tr key={m.membershipId}>
                    <Table.Td>
                      <Badge size="xs" variant="outline" color={m.principalType === 'GROUP' ? 'cyan' : 'gray'}>
                        {m.principalType}
                      </Badge>
                    </Table.Td>
                    <Table.Td ff="monospace" fw={600}>
                      {m.principalId}
                    </Table.Td>
                    <Table.Td>
                      {canManage ? (
                        <Select
                          size="xs"
                          data={['PROJECT_ADMIN', 'EDITOR', 'RUNNER', 'VIEWER']}
                          value={m.role}
                          onChange={(v) => v && handleChangeRole(m, v as ProjectRole)}
                        />
                      ) : (
                        <Badge size="xs" variant="light" color={roleBadgeColor(m.role)}>
                          {m.role}
                        </Badge>
                      )}
                    </Table.Td>
                    <Table.Td c="dimmed">{m.grantedBy || 'system'}</Table.Td>
                    {canManage && (
                      <Table.Td ta="right">
                        <Tooltip label="Remove access">
                          <ActionIcon
                            size="sm"
                            variant="subtle"
                            color="red"
                            onClick={() => handleRevoke(m.membershipId)}
                          >
                            <Trash2 size={14} />
                          </ActionIcon>
                        </Tooltip>
                      </Table.Td>
                    )}
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          )}
        </Stack>
      </Card>

      {/* Role Capabilities Reference Matrix */}
      {roleCapabilities.length > 0 && (
        <Card withBorder shadow="xs" padding="md">
          <Stack gap="xs">
            <Group gap="xs">
              <ShieldCheck size={16} />
              <Title order={5}>Role Permissions Matrix</Title>
            </Group>
            <Table fz="xs" withTableBorder>
              <Table.Thead>
                <Table.Tr>
                  <Table.Th w={140}>Role</Table.Th>
                  <Table.Th>What This Role Can &amp; Cannot Do</Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {roleCapabilities.map((rc) => (
                  <Table.Tr key={rc.role}>
                    <Table.Td>
                      <Badge size="xs" variant="light" color={roleBadgeColor(rc.role)}>
                        {rc.role}
                      </Badge>
                    </Table.Td>
                    <Table.Td>{rc.description}</Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </Stack>
        </Card>
      )}

      {/* Project Audit Trail + Danger Zone (PROJECT_ADMIN / APP_ADMIN only) */}
      {canManage && (
        <Card withBorder shadow="xs" padding="md">
          <Stack gap="sm">
            <Title order={5}>Project Audit Trail ({auditEvents.length})</Title>
            {auditEvents.length === 0 ? (
              <Text size="xs" c="dimmed">
                No audit events recorded for {workspace} yet.
              </Text>
            ) : (
              <ScrollArea mah={260} offsetScrollbars>
                <Table fz="xs" withTableBorder highlightOnHover>
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>Time</Table.Th>
                      <Table.Th>Action</Table.Th>
                      <Table.Th>Actor</Table.Th>
                      <Table.Th>Details</Table.Th>
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {auditEvents.map((ev) => (
                      <Table.Tr key={ev.eventId}>
                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                          {new Date(ev.occurredAt).toLocaleString()}
                        </Table.Td>
                        <Table.Td>
                          <Badge
                            size="xs"
                            variant="light"
                            color={
                              ev.action.includes('DENIED') || ev.action.includes('VIOLATION') || ev.action.includes('DELETE')
                                ? 'red'
                                : ev.action.includes('MASK')
                                  ? 'teal'
                                  : 'indigo'
                            }
                          >
                            {ev.action}
                          </Badge>
                        </Table.Td>
                        <Table.Td>{ev.actorEmail || ev.actorId || 'system'}</Table.Td>
                        <Table.Td ff="monospace" c="dimmed">
                          {ev.metadata && Object.keys(ev.metadata).length > 0 ? JSON.stringify(ev.metadata) : '—'}
                        </Table.Td>
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </Table>
              </ScrollArea>
            )}
          </Stack>
        </Card>
      )}

      {canManage && allowProjectDelete && (
        <Card withBorder shadow="xs" padding="md" style={{ borderColor: 'var(--mantine-color-red-4)' }}>
          <Group justify="space-between" align="center" wrap="wrap">
            <div>
              <Text size="sm" fw={700} c="red">
                Danger Zone
              </Text>
              <Text size="xs" c="dimmed">
                Permanently delete project <strong>{workspace}</strong>, its DDL/CSV files, revision history, memberships, and run artifacts.
              </Text>
            </div>
            <Button size="xs" color="red" variant="light" leftSection={<Trash2 size={14} />} onClick={onRequestDelete}>
              Delete Project
            </Button>
          </Group>
        </Card>
      )}
    </Stack>
  );
}
