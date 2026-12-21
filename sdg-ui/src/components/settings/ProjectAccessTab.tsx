import { useState } from 'react';
import {
  ActionIcon,
  Alert,
  Autocomplete,
  Badge,
  Button,
  Code,
  Collapse,
  Group,
  Loader,
  Paper,
  SegmentedControl,
  Select,
  Stack,
  Table,
  Text,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ChevronDown, ChevronRight, Plus, ShieldCheck, Trash2 } from 'lucide-react';
import { api } from '../../api';
import type { AdminUserRecord, MembershipRecord, ProjectRole, RoleCapabilityRow, TeamRecord } from '../../types';
import { roleBadgeColor } from '../../utils/projectHelpers';

const ROLE_OPTIONS: { value: ProjectRole; label: string }[] = [
  { value: 'PROJECT_ADMIN', label: 'PROJECT_ADMIN — Full project & RBAC owner' },
  { value: 'EDITOR', label: 'EDITOR — Edit rules, schemas & PII policies' },
  { value: 'RUNNER', label: 'RUNNER — Run jobs & Copy/Mask (PII locked)' },
  { value: 'VIEWER', label: 'VIEWER — Read-only inspection' },
];

const KNOWN_GROUPS = ['sdg-project-leads', 'sdg-editors', 'sdg-qa-runners', 'sdg-auditors'];

interface ProjectAccessTabProps {
  workspace: string;
  canManage: boolean;
  loading: boolean;
  memberships: MembershipRecord[];
  roleCapabilities: RoleCapabilityRow[];
  users: AdminUserRecord[];
  teams: TeamRecord[];
  onReload: () => Promise<void>;
}

export function ProjectAccessTab({
  workspace,
  canManage,
  loading,
  memberships,
  roleCapabilities,
  users,
  teams,
  onReload,
}: ProjectAccessTabProps) {
  const [showRoleMatrix, setShowRoleMatrix] = useState(false);
  const [principalType, setPrincipalType] = useState<'USER' | 'GROUP'>('USER');
  const [principalId, setPrincipalId] = useState('');
  const [grantRole, setGrantRole] = useState<ProjectRole>('EDITOR');
  const [savingMember, setSavingMember] = useState(false);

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
      await onReload();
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
      await onReload();
    } catch (e) {
      notifications.show({ title: 'Role update failed', message: String(e), color: 'red' });
    }
  }

  async function handleRevoke(membershipId: string) {
    try {
      await api.revokeMembership(workspace, membershipId);
      notifications.show({ title: 'Access revoked', message: 'Removed project membership.', color: 'gray' });
      await onReload();
    } catch (e) {
      notifications.show({ title: 'Revoke failed', message: String(e), color: 'red' });
    }
  }

  const userSuggestions = Array.from(new Set(users.map((u) => u.email)));

  return (
    <Stack gap="md">
      <Group justify="space-between" wrap="wrap">
        <Text size="xs" c="dimmed">
          Manage individual users and OIDC/Entra/Keycloak groups with access to <strong>{workspace}</strong>.
          Platform-wide users &amp; teams are managed in the <strong>Admin Portal</strong> (User Menu).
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
              label={
                principalType === 'USER'
                  ? 'User Email (pick existing or type any email)'
                  : 'SDG Team or Entra/OIDC Group'
              }
              placeholder={
                principalType === 'USER'
                  ? 'e.g. qa@sdg.local or alice@company.com'
                  : 'Pick an SDG team or type group name'
              }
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
            No explicit user or group memberships yet. Only Platform Admins (<Code fz="11px">APP_ADMIN</Code>) can see
            this project until you grant access above.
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
                  <Badge size="xs" variant="outline" color="gray">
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
                        className="sdg-danger-hover"
                        size="sm"
                        variant="subtle"
                        color="gray"
                        aria-label={`Remove access for ${m.principalId}`}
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

      {roleCapabilities.length > 0 && (
        <div>
          <Button
            size="compact-xs"
            variant="subtle"
            color="gray"
            leftSection={showRoleMatrix ? <ChevronDown size={13} /> : <ChevronRight size={13} />}
            rightSection={<ShieldCheck size={12} />}
            onClick={() => setShowRoleMatrix((v) => !v)}
          >
            {showRoleMatrix ? 'Hide Role Permissions Reference' : 'View Role Permissions Reference'}
          </Button>
          <Collapse in={showRoleMatrix}>
            <Table fz="xs" withTableBorder mt="xs">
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
          </Collapse>
        </div>
      )}
    </Stack>
  );
}
