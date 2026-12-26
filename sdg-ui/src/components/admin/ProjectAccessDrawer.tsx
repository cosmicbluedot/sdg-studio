import {
  ActionIcon,
  Autocomplete,
  Badge,
  Button,
  Group,
  Loader,
  Paper,
  SegmentedControl,
  Select,
  Stack,
  Table,
  Text,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Plus, Search, Trash2 } from 'lucide-react';
import { useCallback, useEffect, useState } from 'react';
import { api } from '../../api';
import type { MembershipRecord, ProjectRole } from '../../types';
import { StudioDrawer } from '../ui';

export interface ProjectAccessDrawerProps {
  projectName: string | null;
  onClose: () => void;
  teamNameOptions: string[];
  userEmailOptions: string[];
  onMembershipChanged: () => void;
}

export function ProjectAccessDrawer({
  projectName,
  onClose,
  teamNameOptions,
  userEmailOptions,
  onMembershipChanged,
}: ProjectAccessDrawerProps) {
  const [members, setMembers] = useState<MembershipRecord[]>([]);
  const [loading, setLoading] = useState(false);
  const [search, setSearch] = useState('');
  const [grantType, setGrantType] = useState<'USER' | 'GROUP'>('GROUP');
  const [grantPrincipal, setGrantPrincipal] = useState('');
  const [grantRole, setGrantRole] = useState<ProjectRole>('EDITOR');
  const [grantSaving, setGrantSaving] = useState(false);

  const loadMembers = useCallback(async (name: string) => {
    setLoading(true);
    try {
      const res = await api.listMemberships(name);
      setMembers(res.memberships);
    } catch (e) {
      notifications.show({ title: 'Load failed', message: String(e), color: 'red' });
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (!projectName) return;
    setSearch('');
    setGrantPrincipal('');
    void loadMembers(projectName);
  }, [projectName, loadMembers]);

  async function handleGrantProjectMember() {
    if (!projectName || !grantPrincipal.trim()) return;
    setGrantSaving(true);
    try {
      await api.grantMembership(projectName, {
        principalType: grantType,
        principalId: grantPrincipal.trim(),
        role: grantRole,
      });
      setGrantPrincipal('');
      notifications.show({
        title: 'Access granted',
        message: `${grantPrincipal.trim()} → ${grantRole} on ${projectName}`,
        color: 'teal',
      });
      await loadMembers(projectName);
      onMembershipChanged();
    } catch (e) {
      notifications.show({ title: 'Grant failed', message: String(e), color: 'red' });
    } finally {
      setGrantSaving(false);
    }
  }

  async function handleChangeProjectRole(m: MembershipRecord, nextRole: ProjectRole) {
    if (!projectName || nextRole === m.role) return;
    try {
      await api.grantMembership(projectName, {
        principalType: m.principalType,
        principalId: m.principalId,
        role: nextRole,
      });
      notifications.show({ title: 'Role updated', message: `${m.principalId} is now ${nextRole}`, color: 'teal' });
      await loadMembers(projectName);
      onMembershipChanged();
    } catch (e) {
      notifications.show({ title: 'Update failed', message: String(e), color: 'red' });
    }
  }

  async function handleRevokeProjectMember(membershipId: string) {
    if (!projectName) return;
    try {
      await api.revokeMembership(projectName, membershipId);
      notifications.show({ title: 'Access removed', message: 'Membership revoked.', color: 'gray' });
      await loadMembers(projectName);
      onMembershipChanged();
    } catch (e) {
      notifications.show({ title: 'Revoke failed', message: String(e), color: 'red' });
    }
  }

  const filteredMembers = members.filter((m) => {
    const q = search.trim().toLowerCase();
    return !q || m.principalId.toLowerCase().includes(q) || m.role.toLowerCase().includes(q);
  });

  return (
    <StudioDrawer
      opened={projectName !== null}
      onClose={onClose}
      tier="medium"
      title={
        <div>
          <Text size="10px" fw={700} tt="uppercase" c="dimmed">
            Project Access Inspector
          </Text>
          <Text size="sm" fw={700} ff="monospace">
            {projectName}
          </Text>
        </div>
      }
      footer={
        <Button size="xs" variant="default" onClick={onClose}>
          Close
        </Button>
      }
    >
      <Stack gap="md">
        <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
          <Stack gap="xs">
            <Text size="xs" fw={600}>
              Grant Access to a Team or User
            </Text>
            <Group gap="xs" wrap="nowrap" align="center">
              <SegmentedControl
                size="xs"
                value={grantType}
                onChange={(v) => {
                  setGrantType(v as 'USER' | 'GROUP');
                  setGrantPrincipal('');
                }}
                data={[
                  { value: 'GROUP', label: 'Team' },
                  { value: 'USER', label: 'User' },
                ]}
              />
              <Autocomplete
                size="xs"
                style={{ flex: 1, minWidth: 160 }}
                placeholder={grantType === 'GROUP' ? 'Pick SDG team or group' : 'Pick or type user email'}
                data={grantType === 'GROUP' ? teamNameOptions : userEmailOptions}
                value={grantPrincipal}
                onChange={setGrantPrincipal}
              />
              <Select
                size="xs"
                w={140}
                data={['PROJECT_ADMIN', 'EDITOR', 'RUNNER', 'VIEWER']}
                value={grantRole}
                onChange={(v) => setGrantRole((v as ProjectRole) ?? 'EDITOR')}
              />
              <Button
                size="xs"
                style={{ flexShrink: 0 }}
                leftSection={<Plus size={13} aria-hidden="true" />}
                loading={grantSaving}
                disabled={!grantPrincipal.trim()}
                onClick={() => void handleGrantProjectMember()}
              >
                Grant
              </Button>
            </Group>
          </Stack>
        </Paper>

        {members.length > 5 && (
          <TextInput
            size="xs"
            leftSection={<Search size={13} aria-hidden="true" />}
            placeholder="Filter project grants..."
            value={search}
            onChange={(e) => setSearch(e.currentTarget.value)}
          />
        )}

        {loading ? (
          <Group justify="center" py="lg">
            <Loader size="sm" />
          </Group>
        ) : (
          <Table fz="xs" withTableBorder>
            <Table.Thead>
              <Table.Tr>
                <Table.Th scope="col" w={72}>
                  Type
                </Table.Th>
                <Table.Th scope="col">Principal</Table.Th>
                <Table.Th scope="col" w={165}>
                  Role
                </Table.Th>
                <Table.Th scope="col" w={44} />
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {filteredMembers.length === 0 ? (
                <Table.Tr>
                  <Table.Td colSpan={4} ta="center" c="dimmed" py="md">
                    No members assigned yet (APP_ADMIN only).
                  </Table.Td>
                </Table.Tr>
              ) : (
                filteredMembers.map((m) => (
                  <Table.Tr key={m.membershipId}>
                    <Table.Td>
                      <Badge size="xs" variant="outline" color="gray">
                        {m.principalType === 'GROUP' ? 'TEAM' : 'USER'}
                      </Badge>
                    </Table.Td>
                    <Table.Td ff="monospace">{m.principalId}</Table.Td>
                    <Table.Td>
                      <Select
                        size="xs"
                        data={['PROJECT_ADMIN', 'EDITOR', 'RUNNER', 'VIEWER']}
                        value={m.role}
                        onChange={(v) => {
                          if (v) void handleChangeProjectRole(m, v as ProjectRole);
                        }}
                      />
                    </Table.Td>
                    <Table.Td ta="right">
                      <ActionIcon
                        className="sdg-danger-hover"
                        size="sm"
                        variant="subtle"
                        color="gray"
                        aria-label={`Revoke access for ${m.principalId}`}
                        onClick={() => void handleRevokeProjectMember(m.membershipId)}
                      >
                        <Trash2 size={13} />
                      </ActionIcon>
                    </Table.Td>
                  </Table.Tr>
                ))
              )}
            </Table.Tbody>
          </Table>
        )}
      </Stack>
    </StudioDrawer>
  );
}
