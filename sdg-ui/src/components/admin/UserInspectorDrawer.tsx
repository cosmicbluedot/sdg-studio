import {
  ActionIcon,
  Badge,
  Button,
  Group,
  Loader,
  Paper,
  Select,
  Stack,
  Switch,
  Table,
  Text,
  TextInput,
} from '@mantine/core';
import { Search, X } from 'lucide-react';
import type { AdminUserRecord } from '../../types';
import { roleBadgeColor } from '../../utils/projectHelpers';
import { StudioDrawer } from '../ui';

export interface UserInspectorDrawerProps {
  opened: boolean;
  onClose: () => void;
  userDetail: AdminUserRecord | null;
  loading: boolean;
  busy: boolean;
  currentUserId: string | null;
  teamNameOptions: string[];
  projSearch: string;
  onProjSearchChange: (val: string) => void;
  addTeam: string | null;
  onAddTeamChange: (val: string | null) => void;
  onRequestToggleAppAdmin: (nextVal: boolean) => void;
  onAddToTeam: () => void;
  onRemoveFromTeam: (teamName: string) => void;
}

export function UserInspectorDrawer({
  opened,
  onClose,
  userDetail,
  loading,
  busy,
  currentUserId,
  teamNameOptions,
  projSearch,
  onProjSearchChange,
  addTeam,
  onAddTeamChange,
  onRequestToggleAppAdmin,
  onAddToTeam,
  onRemoveFromTeam,
}: UserInspectorDrawerProps) {
  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="narrow"
      title={
        <div>
          <Text size="10px" fw={700} tt="uppercase" c="dimmed">
            User Access Inspector
          </Text>
          <Text size="sm" fw={700}>
            {userDetail?.displayName ?? 'Loading...'}
          </Text>
        </div>
      }
      footer={
        <Button size="xs" variant="default" onClick={onClose}>
          Close
        </Button>
      }
    >
      {loading && !userDetail ? (
        <Group justify="center" py="lg">
          <Loader size="sm" />
        </Group>
      ) : userDetail ? (
        <Stack gap="md">
          <div>
            <Text size="xs" ff="monospace">
              {userDetail.email}
            </Text>
            <Text size="11px" c="dimmed">
              Issuer: {userDetail.issuer} · Last login:{' '}
              {userDetail.lastLoginAt ? new Date(userDetail.lastLoginAt).toLocaleString() : '—'}
            </Text>
          </div>

          <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
            <Group justify="space-between" wrap="nowrap">
              <div>
                <Text size="xs" fw={700}>
                  Global APP_ADMIN Privilege
                </Text>
                <Text size="11px" c="dimmed">
                  Full governance across all projects, DB teams, users, audit log, and JDBC drivers.
                </Text>
              </div>
              <Switch
                size="sm"
                color="gray"
                aria-label="Global APP_ADMIN privilege"
                checked={userDetail.appAdmin}
                disabled={busy || (userDetail.userId === currentUserId && userDetail.appAdmin)}
                onChange={(e) => onRequestToggleAppAdmin(e.currentTarget.checked)}
              />
            </Group>
          </Paper>

          <Stack gap="xs">
            <Text size="xs" fw={700}>
              DB Team Memberships ({(userDetail.teams ?? []).length})
            </Text>
            <Group gap={6} wrap="wrap">
              {(userDetail.teams ?? []).length === 0 ? (
                <Text size="xs" c="dimmed" fs="italic">
                  Not a member of any DB team yet.
                </Text>
              ) : (
                (userDetail.teams ?? []).map((tn) => (
                  <Badge
                    key={tn}
                    size="sm"
                    variant="light"
                    color="gray"
                    tt="none"
                    styles={{ root: { minHeight: 24, paddingInlineEnd: 2 } }}
                    rightSection={
                      <ActionIcon
                        size={24}
                        variant="transparent"
                        color="gray"
                        aria-label={`Remove from team ${tn}`}
                        onClick={() => onRemoveFromTeam(tn)}
                      >
                        <X size={11} aria-hidden="true" />
                      </ActionIcon>
                    }
                  >
                    {tn}
                  </Badge>
                ))
              )}
            </Group>
            <Group gap="xs" wrap="nowrap">
              <Select
                size="xs"
                style={{ flex: 1 }}
                placeholder="Add user to a DB team..."
                searchable
                data={teamNameOptions.filter((t) => !(userDetail.teams ?? []).includes(t))}
                value={addTeam}
                onChange={onAddTeamChange}
              />
              <Button size="xs" variant="light" loading={busy} disabled={!addTeam} onClick={onAddToTeam}>
                Add to Team
              </Button>
            </Group>
          </Stack>

          <Stack gap="xs">
            <Group justify="space-between" align="center">
              <Text size="xs" fw={700}>
                Effective Project Access ({(userDetail.projectRoles ?? []).length})
              </Text>
              <TextInput
                size="xs"
                w={190}
                leftSection={<Search size={12} aria-hidden="true" />}
                placeholder="Filter projects..."
                value={projSearch}
                onChange={(e) => onProjSearchChange(e.currentTarget.value)}
              />
            </Group>
            <Table fz="xs" withTableBorder>
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>Project</Table.Th>
                  <Table.Th w={135}>Effective Role</Table.Th>
                  <Table.Th w={140}>Granted Via</Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {(userDetail.projectRoles ?? [])
                  .filter((pr) => {
                    const q = projSearch.trim().toLowerCase();
                    return (
                      !q ||
                      pr.projectName.toLowerCase().includes(q) ||
                      pr.role.toLowerCase().includes(q) ||
                      pr.source.toLowerCase().includes(q)
                    );
                  })
                  .map((pr) => (
                    <Table.Tr key={`${pr.projectName}:${pr.role}`}>
                      <Table.Td ff="monospace" fw={600}>
                        {pr.projectName}
                      </Table.Td>
                      <Table.Td>
                        <Badge size="xs" variant="light" color={roleBadgeColor(pr.role)}>
                          {pr.role}
                        </Badge>
                      </Table.Td>
                      <Table.Td c="dimmed" ff="monospace">
                        {pr.source}
                      </Table.Td>
                    </Table.Tr>
                  ))}
              </Table.Tbody>
            </Table>
          </Stack>
        </Stack>
      ) : null}
    </StudioDrawer>
  );
}
