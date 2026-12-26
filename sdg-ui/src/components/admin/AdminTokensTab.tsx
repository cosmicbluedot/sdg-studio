import {
  Alert,
  Badge,
  Button,
  Code,
  CopyButton,
  Group,
  Loader,
  NumberInput,
  Paper,
  Select,
  Stack,
  Table,
  Text,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Check, Copy, Plus } from 'lucide-react';
import { useCallback, useEffect, useState } from 'react';
import { api } from '../../api';
import type { ApiTokenRecord, CreatedApiToken, ProjectRole } from '../../types';
import { roleBadgeColor } from '../../utils/projectHelpers';
import { StudioConfirmModal } from '../ui';

export interface AdminTokensTabProps {
  active: boolean;
  refreshKey: number;
  isAppAdmin: boolean;
  defaultProjectScope: string;
  onSummaryChanged: () => Promise<void>;
}

export function AdminTokensTab({
  active,
  refreshKey,
  isAppAdmin,
  defaultProjectScope,
  onSummaryChanged,
}: AdminTokensTabProps) {
  const [tokens, setTokens] = useState<ApiTokenRecord[]>([]);
  const [loadingTokens, setLoadingTokens] = useState(false);

  const [tokenName, setTokenName] = useState('');
  const [tokenScope, setTokenScope] = useState(defaultProjectScope);
  const [tokenRole, setTokenRole] = useState<ProjectRole>('RUNNER');
  const [tokenDays, setTokenDays] = useState<number>(90);
  const [creatingToken, setCreatingToken] = useState(false);
  const [justCreatedToken, setJustCreatedToken] = useState<CreatedApiToken | null>(null);
  const [revokeTarget, setRevokeTarget] = useState<ApiTokenRecord | null>(null);
  const [revoking, setRevoking] = useState(false);

  useEffect(() => {
    if (!isAppAdmin && defaultProjectScope) {
      setTokenScope((prev) => prev || defaultProjectScope);
    }
  }, [isAppAdmin, defaultProjectScope]);

  const loadTokens = useCallback(async () => {
    setLoadingTokens(true);
    try {
      setTokens(await api.listAdminTokens());
    } catch (e) {
      notifications.show({ title: 'Failed loading tokens', message: String(e), color: 'red' });
    } finally {
      setLoadingTokens(false);
    }
  }, []);

  useEffect(() => {
    if (!active || refreshKey < 0) return;
    void loadTokens();
  }, [active, refreshKey, loadTokens]);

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
      await onSummaryChanged();
      await loadTokens();
    } catch (e) {
      notifications.show({ title: 'Token creation failed', message: String(e), color: 'red' });
    } finally {
      setCreatingToken(false);
    }
  }

  async function handleConfirmRevokeToken() {
    if (!revokeTarget) return;
    setRevoking(true);
    try {
      await api.revokeApiToken(revokeTarget.tokenId);
      setRevokeTarget(null);
      notifications.show({ title: 'Token revoked', message: 'API token invalidated.', color: 'gray' });
      await onSummaryChanged();
      await loadTokens();
    } catch (e) {
      notifications.show({ title: 'Revoke failed', message: String(e), color: 'red' });
    } finally {
      setRevoking(false);
    }
  }

  return (
    <Stack gap="sm">
      <Alert color="teal" variant="light" p="xs">
        <Text size="xs">
          <strong>Headless CI/CD API Tokens:</strong> GitHub Actions, Jenkins, or scheduled jobs cannot complete browser
          SSO/MFA. Mint a least-privilege token (<Code fz="11px">sdg_pat_...</Code>) scoped to one project with{' '}
          <Code fz="11px">RUNNER</Code> access — stored exclusively as a SHA-256 hash.
        </Text>
      </Alert>

      {justCreatedToken && (
        <Alert
          color="teal"
          variant="light"
          title="Copy your API token now — shown only once!"
          withCloseButton
          closeButtonLabel="Dismiss token secret"
          onClose={() => setJustCreatedToken(null)}
        >
          <Group justify="space-between" wrap="nowrap" gap="xs">
            <Code block style={{ flex: 1 }}>
              {justCreatedToken.plaintextSecret}
            </Code>
            <CopyButton value={justCreatedToken.plaintextSecret}>
              {({ copied, copy }) => (
                <Button
                  size="xs"
                  color={copied ? 'teal' : 'indigo'}
                  leftSection={copied ? <Check size={13} /> : <Copy size={13} />}
                  onClick={copy}
                >
                  {copied ? 'Copied' : 'Copy'}
                </Button>
              )}
            </CopyButton>
          </Group>
        </Alert>
      )}

      <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
        <Group align="flex-end" gap="xs" wrap="wrap">
          <TextInput
            size="xs"
            label="Token Name"
            placeholder="e.g. nightly-qa-refresh"
            style={{ flex: 1, minWidth: 180 }}
            value={tokenName}
            onChange={(e) => setTokenName(e.currentTarget.value)}
          />
          <TextInput
            size="xs"
            label={isAppAdmin ? 'Project Scope (blank = all)' : 'Project Scope'}
            placeholder="e.g. ecommerce-postgres"
            w={190}
            value={tokenScope}
            onChange={(e) => setTokenScope(e.currentTarget.value)}
          />
          <Select
            size="xs"
            label="Role Cap"
            w={145}
            data={['RUNNER', 'EDITOR', 'VIEWER', 'PROJECT_ADMIN']}
            value={tokenRole}
            onChange={(v) => setTokenRole((v as ProjectRole) ?? 'RUNNER')}
          />
          <NumberInput
            size="xs"
            label="Days"
            w={80}
            min={1}
            max={365}
            value={tokenDays}
            onChange={(v) => setTokenDays(Number(v) || 90)}
          />
          <Button
            size="xs"
            color="indigo"
            leftSection={<Plus size={13} />}
            loading={creatingToken}
            disabled={!tokenName.trim()}
            onClick={() => void handleCreateToken()}
          >
            Create Token
          </Button>
        </Group>
      </Paper>

      {loadingTokens ? (
        <Group justify="center" py="md">
          <Loader size="sm" />
        </Group>
      ) : (
        <Table fz="xs" withTableBorder>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>Name</Table.Th>
              <Table.Th>Project Scope</Table.Th>
              <Table.Th>Role</Table.Th>
              <Table.Th>Expires</Table.Th>
              <Table.Th>Status</Table.Th>
              <Table.Th w={70} />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {tokens.length === 0 ? (
              <Table.Tr>
                <Table.Td colSpan={6} ta="center" c="dimmed" py="md">
                  No CI/CD API tokens created yet.
                </Table.Td>
              </Table.Tr>
            ) : (
              tokens.map((t) => (
                <Table.Tr key={t.tokenId}>
                  <Table.Td fw={600}>{t.tokenName}</Table.Td>
                  <Table.Td ff="monospace">{t.projectScope || 'All accessible'}</Table.Td>
                  <Table.Td>
                    <Badge size="xs" variant="light" color={roleBadgeColor(t.role)}>
                      {t.role}
                    </Badge>
                  </Table.Td>
                  <Table.Td c="dimmed">{t.expiresAt ? new Date(t.expiresAt).toLocaleDateString() : 'Never'}</Table.Td>
                  <Table.Td>
                    <Badge size="xs" color={t.revokedAt ? 'red' : 'teal'} variant="light">
                      {t.revokedAt ? 'Revoked' : 'Active'}
                    </Badge>
                  </Table.Td>
                  <Table.Td ta="right">
                    {!t.revokedAt && (
                      <Button size="compact-xs" variant="subtle" color="red" onClick={() => setRevokeTarget(t)}>
                        Revoke
                      </Button>
                    )}
                  </Table.Td>
                </Table.Tr>
              ))
            )}
          </Table.Tbody>
        </Table>
      )}

      <StudioConfirmModal
        opened={revokeTarget !== null}
        onClose={() => setRevokeTarget(null)}
        onConfirm={handleConfirmRevokeToken}
        title="Revoke API Token?"
        description={
          <Text size="xs" c="dimmed">
            Immediately invalidate token <strong>{revokeTarget?.tokenName}</strong>? Any CI/CD jobs using this token
            will fail authentication.
          </Text>
        }
        confirmLabel="Revoke Token"
        confirmColor="red"
        loading={revoking}
      />
    </Stack>
  );
}
