import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Code,
  CopyButton,
  Group,
  Loader,
  NumberInput,
  ScrollArea,
  SegmentedControl,
  Select,
  Stack,
  Table,
  Tabs,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Check, Copy, KeyRound, Plus, ShieldCheck, Trash2, Users } from 'lucide-react';
import { useCallback, useEffect, useState } from 'react';
import { api } from '../../api';
import type { ApiTokenRecord, AuthMeResponse, CreatedApiToken, MembershipRecord, ProjectRole } from '../../types';
import { roleBadgeColor } from '../../utils/projectHelpers';
import { StudioDrawer } from '../ui';

interface AccessControlModalProps {
  opened: boolean;
  workspace: string | null;
  authMe: AuthMeResponse | null;
  onClose: () => void;
}

const ROLE_OPTIONS: { value: ProjectRole; label: string }[] = [
  { value: 'PROJECT_ADMIN', label: 'PROJECT_ADMIN — Full project & RBAC control' },
  { value: 'EDITOR', label: 'EDITOR — Edit rules, schemas & PII policies' },
  { value: 'RUNNER', label: 'RUNNER — Run jobs & Copy/Mask (cannot weaken PII)' },
  { value: 'VIEWER', label: 'VIEWER — Read-only inspection' },
];

export { roleBadgeColor };

export function AccessControlModal({ opened, workspace, authMe, onClose }: AccessControlModalProps) {
  const [tab, setTab] = useState<string>('memberships');
  const [loading, setLoading] = useState(false);

  // Project Memberships state
  const [myRole, setMyRole] = useState<ProjectRole>('VIEWER');
  const [canManage, setCanManage] = useState(false);
  const [memberships, setMemberships] = useState<MembershipRecord[]>([]);
  const [principalType, setPrincipalType] = useState<'USER' | 'GROUP'>('GROUP');
  const [principalId, setPrincipalId] = useState('');
  const [newRole, setNewRole] = useState<ProjectRole>('EDITOR');
  const [savingMember, setSavingMember] = useState(false);

  // Scoped API Tokens state
  const [tokens, setTokens] = useState<ApiTokenRecord[]>([]);
  const [tokenName, setTokenName] = useState('');
  const [tokenScope, setTokenScope] = useState<string>(workspace ?? '');
  const [tokenRole, setTokenRole] = useState<ProjectRole>('RUNNER');
  const [tokenDays, setTokenDays] = useState<number>(90);
  const [creatingToken, setCreatingToken] = useState(false);
  const [justCreatedToken, setJustCreatedToken] = useState<CreatedApiToken | null>(null);

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [mRes, tRes] = await Promise.all([
        workspace ? api.listMemberships(workspace) : Promise.resolve(null),
        api.listApiTokens(),
      ]);
      if (mRes) {
        setMyRole(mRes.myRole);
        setCanManage(mRes.canManage);
        setMemberships(mRes.memberships);
      }
      setTokens(tRes);
    } catch (e) {
      notifications.show({ title: 'Could not load access settings', message: String(e), color: 'red' });
    } finally {
      setLoading(false);
    }
  }, [workspace]);

  useEffect(() => {
    if (!opened) return;
    setJustCreatedToken(null);
    setTokenScope(workspace ?? '');
    void loadAll();
  }, [opened, workspace, loadAll]);

  async function handleGrantMembership() {
    if (!workspace || !principalId.trim()) return;
    setSavingMember(true);
    try {
      await api.grantMembership(workspace, {
        principalType,
        principalId: principalId.trim(),
        role: newRole,
      });
      setPrincipalId('');
      notifications.show({
        title: 'Access granted',
        message: `Assigned ${newRole} to ${principalType} "${principalId.trim()}"`,
        color: 'teal',
      });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Grant failed', message: String(e), color: 'red' });
    } finally {
      setSavingMember(false);
    }
  }

  async function handleRevokeMembership(id: string) {
    if (!workspace) return;
    try {
      await api.revokeMembership(workspace, id);
      notifications.show({ title: 'Access removed', message: 'Membership revoked.', color: 'gray' });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Revoke failed', message: String(e), color: 'red' });
    }
  }

  async function handleCreateToken() {
    if (!tokenName.trim()) return;
    setCreatingToken(true);
    try {
      const created = await api.createApiToken({
        tokenName: tokenName.trim(),
        projectScope: tokenScope.trim() || null,
        role: tokenRole,
        expiresInDays: tokenDays,
      });
      setJustCreatedToken(created);
      setTokenName('');
      notifications.show({
        title: 'API Token minted',
        message: 'Copy the secret now — it is stored only as a SHA-256 hash and will not be shown again.',
        color: 'teal',
      });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Token creation failed', message: String(e), color: 'red' });
    } finally {
      setCreatingToken(false);
    }
  }

  async function handleRevokeToken(tokenId: string) {
    try {
      await api.revokeApiToken(tokenId);
      notifications.show({ title: 'Token revoked', message: 'API token immediately invalidated.', color: 'gray' });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Revoke failed', message: String(e), color: 'red' });
    }
  }

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      title={`Access Control & API Tokens${workspace ? ` — ${workspace}` : ''}`}
      icon={<ShieldCheck size={16} aria-hidden="true" />}
      badge={
        <Badge size="xs" variant="light" color={roleBadgeColor(authMe?.user?.appAdmin ? 'APP_ADMIN' : myRole)}>
          {authMe?.user?.appAdmin ? 'APP_ADMIN' : myRole}
        </Badge>
      }
      footer={
        <Button size="xs" variant="default" onClick={onClose}>
          Close
        </Button>
      }
    >
      <Tabs value={tab} onChange={(v) => setTab(v ?? 'memberships')}>
        <Tabs.List className="sdg-tabs-strip" mb="md">
          <Tabs.Tab value="memberships" leftSection={<Users size={14} />} disabled={!workspace}>
            Project Access ({memberships.length})
          </Tabs.Tab>
          <Tabs.Tab value="tokens" leftSection={<KeyRound size={14} />}>
            Scoped API Tokens ({tokens.filter((t) => !t.revokedAt).length})
          </Tabs.Tab>
        </Tabs.List>

        <Tabs.Panel value="memberships">
          {loading ? (
            <Group justify="center" py="xl">
              <Loader size="sm" />
            </Group>
          ) : (
            <Stack gap="sm">
              <Alert color="indigo" variant="light" p="xs">
                <Text size="xs">
                  Assign individual <strong>USER</strong> emails or OIDC/Entra/Keycloak <strong>GROUP</strong> names.{' '}
                  <strong>PII Separation of Duties:</strong> <Code fz="11px">RUNNER</Code> accounts can run generation
                  &amp; Copy/Mask jobs, but are blocked from removing or weakening saved PII masking rules.
                </Text>
              </Alert>

              {canManage && (
                <Group align="flex-end" gap="xs" wrap="wrap">
                  <Stack gap={4}>
                    <Text size="xs" fw={500}>
                      Principal Type
                    </Text>
                    <SegmentedControl
                      size="xs"
                      value={principalType}
                      onChange={(v) => setPrincipalType(v as 'USER' | 'GROUP')}
                      data={[
                        { value: 'GROUP', label: 'OIDC Group' },
                        { value: 'USER', label: 'User Email' },
                      ]}
                    />
                  </Stack>
                  <TextInput
                    size="xs"
                    label={principalType === 'GROUP' ? 'Group Name / Entra Group ID' : 'User Email'}
                    placeholder={principalType === 'GROUP' ? 'e.g. sdg-qa-runners' : 'e.g. alice@company.com'}
                    style={{ flex: 1, minWidth: 200 }}
                    value={principalId}
                    onChange={(e) => setPrincipalId(e.currentTarget.value)}
                  />
                  <Select
                    size="xs"
                    label="Project Role"
                    w={220}
                    data={ROLE_OPTIONS}
                    value={newRole}
                    onChange={(v) => setNewRole((v as ProjectRole) ?? 'EDITOR')}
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
              )}

              <ScrollArea h={310} offsetScrollbars>
                <Table fz="xs" highlightOnHover withTableBorder>
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>Type</Table.Th>
                      <Table.Th>Principal</Table.Th>
                      <Table.Th>Role</Table.Th>
                      <Table.Th>Granted By</Table.Th>
                      {canManage && <Table.Th w={50} />}
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {memberships.map((m) => (
                      <Table.Tr key={m.membershipId}>
                        <Table.Td>
                          <Badge size="xs" variant="outline" color={m.principalType === 'GROUP' ? 'gray' : 'gray'}>
                            {m.principalType}
                          </Badge>
                        </Table.Td>
                        <Table.Td>
                          <Text size="xs" ff="monospace">
                            {m.principalId}
                          </Text>
                        </Table.Td>
                        <Table.Td>
                          <Badge size="xs" variant="light" color={roleBadgeColor(m.role)}>
                            {m.role}
                          </Badge>
                        </Table.Td>
                        <Table.Td>
                          <Text size="xs" c="dimmed">
                            {m.grantedBy || 'system'}
                          </Text>
                        </Table.Td>
                        {canManage && (
                          <Table.Td>
                            <Tooltip label="Revoke access">
                              <ActionIcon
                                className="sdg-danger-hover"
                                size="sm"
                                variant="subtle"
                                color="gray"
                                aria-label={`Revoke access for ${m.principalId}`}
                                onClick={() => handleRevokeMembership(m.membershipId)}
                              >
                                <Trash2 size={13} aria-hidden="true" />
                              </ActionIcon>
                            </Tooltip>
                          </Table.Td>
                        )}
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </Table>
              </ScrollArea>
            </Stack>
          )}
        </Tabs.Panel>

        <Tabs.Panel value="tokens">
          <Stack gap="sm">
            <Text size="xs" c="dimmed">
              Create least-privilege API tokens (<Code fz="11px">sdg_pat_...</Code>) for GitHub Actions, GitLab CI, or{' '}
              <Code fz="11px">sdg-cli</Code>. Secrets are hashed with SHA-256 and never stored in plaintext.
            </Text>

            {justCreatedToken && (
              <Alert
                color="teal"
                variant="light"
                title="Copy your new API token now (shown once)"
                withCloseButton
                closeButtonLabel="Dismiss token secret"
                onClose={() => setJustCreatedToken(null)}
              >
                <Stack gap={6}>
                  <Group gap="xs" wrap="nowrap">
                    <Code style={{ flex: 1, fontSize: 11, wordBreak: 'break-all' }}>
                      {justCreatedToken.plaintextSecret}
                    </Code>
                    <CopyButton value={justCreatedToken.plaintextSecret}>
                      {({ copied, copy }) => (
                        <Button
                          size="compact-xs"
                          color={copied ? 'teal' : 'indigo'}
                          leftSection={copied ? <Check size={12} /> : <Copy size={12} />}
                          onClick={copy}
                        >
                          {copied ? 'Copied' : 'Copy'}
                        </Button>
                      )}
                    </CopyButton>
                  </Group>
                  <Text size="11px" ff="monospace" c="dimmed">
                    curl -H &quot;X-SDG-API-Key: {justCreatedToken.plaintextSecret}&quot;
                    http://localhost:8080/api/v1/projects
                  </Text>
                </Stack>
              </Alert>
            )}

            <Group align="flex-end" gap="xs" wrap="wrap">
              <TextInput
                size="xs"
                label="Token Name"
                placeholder="e.g. github-actions-qa-runner"
                style={{ flex: 1, minWidth: 180 }}
                value={tokenName}
                onChange={(e) => setTokenName(e.currentTarget.value)}
              />
              <TextInput
                size="xs"
                label="Project Scope (blank = all)"
                placeholder={authMe?.user?.appAdmin ? 'All projects' : (workspace ?? '')}
                w={180}
                value={tokenScope}
                onChange={(e) => setTokenScope(e.currentTarget.value)}
              />
              <Select
                size="xs"
                label="Role"
                w={160}
                data={[
                  { value: 'RUNNER', label: 'RUNNER' },
                  { value: 'EDITOR', label: 'EDITOR' },
                  { value: 'VIEWER', label: 'VIEWER' },
                  { value: 'PROJECT_ADMIN', label: 'PROJECT_ADMIN' },
                ]}
                value={tokenRole}
                onChange={(v) => setTokenRole((v as ProjectRole) ?? 'RUNNER')}
              />
              <NumberInput
                size="xs"
                label="Days"
                w={76}
                min={1}
                max={365}
                value={tokenDays}
                onChange={(v) => setTokenDays(Number(v) || 90)}
              />
              <Button
                size="xs"
                color="indigo"
                leftSection={<KeyRound size={13} />}
                loading={creatingToken}
                disabled={!tokenName.trim()}
                onClick={handleCreateToken}
              >
                Create Token
              </Button>
            </Group>

            <ScrollArea h={260} offsetScrollbars>
              <Table fz="xs" highlightOnHover withTableBorder>
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Name</Table.Th>
                    <Table.Th>Scope</Table.Th>
                    <Table.Th>Role</Table.Th>
                    <Table.Th>Status / Expires</Table.Th>
                    <Table.Th w={70} />
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {tokens.length === 0 ? (
                    <Table.Tr>
                      <Table.Td colSpan={5}>
                        <Text size="xs" c="dimmed" ta="center" py="md">
                          No API tokens created yet.
                        </Text>
                      </Table.Td>
                    </Table.Tr>
                  ) : (
                    tokens.map((t) => {
                      const revoked = Boolean(t.revokedAt);
                      return (
                        <Table.Tr key={t.tokenId}>
                          <Table.Td fw={500}>{t.tokenName}</Table.Td>
                          <Table.Td ff="monospace">{t.projectScope || 'ALL PROJECTS'}</Table.Td>
                          <Table.Td>
                            <Badge size="xs" variant="light" color={roleBadgeColor(t.role)}>
                              {t.role}
                            </Badge>
                          </Table.Td>
                          <Table.Td>
                            {revoked ? (
                              <Badge size="xs" color="red" variant="light">
                                Revoked
                              </Badge>
                            ) : (
                              <Text size="xs" c="dimmed">
                                {t.expiresAt ? `Expires ${new Date(t.expiresAt).toLocaleDateString()}` : 'Active'}
                              </Text>
                            )}
                          </Table.Td>
                          <Table.Td>
                            {!revoked && (
                              <Button
                                size="compact-xs"
                                variant="subtle"
                                color="red"
                                onClick={() => handleRevokeToken(t.tokenId)}
                              >
                                Revoke
                              </Button>
                            )}
                          </Table.Td>
                        </Table.Tr>
                      );
                    })
                  )}
                </Table.Tbody>
              </Table>
            </ScrollArea>
          </Stack>
        </Tabs.Panel>
      </Tabs>
    </StudioDrawer>
  );
}
