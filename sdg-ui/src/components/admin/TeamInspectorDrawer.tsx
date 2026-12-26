import {
  Autocomplete,
  Badge,
  Button,
  Group,
  Loader,
  Stack,
  Table,
  Tabs,
  Text,
  TextInput,
  UnstyledButton,
} from '@mantine/core';
import { Search, UserPlus } from 'lucide-react';
import type { TeamDetailPageResponse } from '../../types';
import { roleBadgeColor } from '../../utils/projectHelpers';
import { StudioDrawer } from '../ui';
import { PaginationBar } from './PaginationBar';

export interface TeamInspectorDrawerProps {
  teamName: string | null;
  onClose: () => void;
  tab: 'members' | 'projects';
  onTabChange: (tab: 'members' | 'projects') => void;
  detail: TeamDetailPageResponse | null;
  loading: boolean;
  busy: boolean;
  userEmailOptions: string[];
  newMemberEmail: string;
  onNewMemberEmailChange: (val: string) => void;
  onAddMember: () => void;
  onRemoveMember: (email: string) => void;
  memberQuery: string;
  onMemberQueryChange: (val: string) => void;
  onMemberPageChange: (page: number) => void;
  onInspectProject: (projectName: string) => void;
}

export function TeamInspectorDrawer({
  teamName,
  onClose,
  tab,
  onTabChange,
  detail,
  loading,
  busy,
  userEmailOptions,
  newMemberEmail,
  onNewMemberEmailChange,
  onAddMember,
  onRemoveMember,
  memberQuery,
  onMemberQueryChange,
  onMemberPageChange,
  onInspectProject,
}: TeamInspectorDrawerProps) {
  return (
    <StudioDrawer
      opened={teamName !== null}
      onClose={onClose}
      tier="narrow"
      title={
        <div>
          <Text size="10px" fw={700} tt="uppercase" c="dimmed">
            Internal DB Team Inspector
          </Text>
          <Text size="sm" fw={700} ff="monospace">
            {teamName}
          </Text>
        </div>
      }
      footer={
        <Button size="xs" variant="default" onClick={onClose}>
          Close
        </Button>
      }
    >
      {loading && !detail ? (
        <Group justify="center" py="lg">
          <Loader size="sm" />
        </Group>
      ) : detail ? (
        <Stack gap="md">
          {detail.description && (
            <Text size="xs" c="dimmed">
              {detail.description}
            </Text>
          )}

          <Tabs value={tab} onChange={(v) => onTabChange((v as 'members' | 'projects') ?? 'members')}>
            <Tabs.List className="sdg-tabs-strip" mb="sm">
              <Tabs.Tab value="members">Members ({detail.members.totalElements.toLocaleString()})</Tabs.Tab>
              <Tabs.Tab value="projects">Assigned Projects ({detail.assignedProjects.length})</Tabs.Tab>
            </Tabs.List>

            <Tabs.Panel value="members">
              <Stack gap="sm">
                <Group gap="xs" wrap="nowrap">
                  <Autocomplete
                    size="xs"
                    style={{ flex: 1 }}
                    placeholder="Add corporate/SSO email (e.g. alice@company.com)"
                    data={userEmailOptions}
                    value={newMemberEmail}
                    onChange={onNewMemberEmailChange}
                  />
                  <Button
                    size="xs"
                    color="indigo"
                    leftSection={<UserPlus size={13} aria-hidden="true" />}
                    loading={busy}
                    disabled={!newMemberEmail.trim()}
                    onClick={onAddMember}
                  >
                    Add
                  </Button>
                </Group>

                <TextInput
                  size="xs"
                  leftSection={<Search size={13} aria-hidden="true" />}
                  placeholder="Filter team members..."
                  value={memberQuery}
                  onChange={(e) => onMemberQueryChange(e.currentTarget.value)}
                />

                <Table fz="xs" withTableBorder>
                  <Table.Tbody>
                    {detail.members.items.length === 0 ? (
                      <Table.Tr>
                        <Table.Td ta="center" c="dimmed" py="md">
                          No members match this filter.
                        </Table.Td>
                      </Table.Tr>
                    ) : (
                      detail.members.items.map((email) => (
                        <Table.Tr key={email}>
                          <Table.Td ff="monospace">{email}</Table.Td>
                          <Table.Td ta="right" w={80}>
                            <Button
                              size="compact-xs"
                              variant="subtle"
                              color="red"
                              loading={busy}
                              onClick={() => onRemoveMember(email)}
                            >
                              Remove
                            </Button>
                          </Table.Td>
                        </Table.Tr>
                      ))
                    )}
                  </Table.Tbody>
                </Table>

                <PaginationBar
                  page={detail.members.page}
                  totalPages={detail.members.totalPages}
                  totalElements={detail.members.totalElements}
                  size={detail.members.size}
                  onChange={onMemberPageChange}
                />
              </Stack>
            </Tabs.Panel>

            <Tabs.Panel value="projects">
              <Table fz="xs" highlightOnHover withTableBorder>
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Project</Table.Th>
                    <Table.Th w={150}>Granted Role</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {detail.assignedProjects.length === 0 ? (
                    <Table.Tr>
                      <Table.Td colSpan={2} ta="center" c="dimmed" py="md">
                        Not bound to any project yet. Assign it from the Projects tab.
                      </Table.Td>
                    </Table.Tr>
                  ) : (
                    detail.assignedProjects.map((ap) => (
                      <Table.Tr key={ap.projectName}>
                        <Table.Td ff="monospace" fw={600}>
                          <UnstyledButton
                            type="button"
                            onClick={() => {
                              onClose();
                              onInspectProject(ap.projectName);
                            }}
                            style={{ width: '100%', textAlign: 'left', font: 'inherit' }}
                          >
                            {ap.projectName}
                          </UnstyledButton>
                        </Table.Td>
                        <Table.Td>
                          <Badge size="xs" variant="light" color={roleBadgeColor(ap.role)}>
                            {ap.role}
                          </Badge>
                        </Table.Td>
                      </Table.Tr>
                    ))
                  )}
                </Table.Tbody>
              </Table>
            </Tabs.Panel>
          </Tabs>
        </Stack>
      ) : null}
    </StudioDrawer>
  );
}
