import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Code,
  CopyButton,
  Group,
  Loader,
  MultiSelect,
  Stack,
  Table,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { useQueryClient } from '@tanstack/react-query';
import { Check, Copy, Plus, Send, Trash2, Webhook } from 'lucide-react';
import { useEffect, useState } from 'react';
import { api, type WebhookRecord } from '../api';
import { useProjectWebhooksQuery } from '../hooks/useProjectQueries';
import { queryKeys } from '../queryClient';
import { StudioConfirmModal, StudioDrawer, StudioLedgerTable } from './ui';

const WEBHOOK_EVENTS = ['run.completed', 'run.failed', 'schema.drift_detected', 'lease.expired_pending_rollback'];

export function WebhooksTab({ workspace, canEdit }: { workspace: string; canEdit: boolean }) {
  const queryClient = useQueryClient();
  const webhooksQuery = useProjectWebhooksQuery(workspace);
  const hooks = webhooksQuery.data ?? [];
  const loading = webhooksQuery.isLoading;

  const [drawerOpen, setDrawerOpen] = useState(false);
  const [targetUrl, setTargetUrl] = useState('');
  const [events, setEvents] = useState<string[]>(['run.completed', 'run.failed']);
  const [creating, setCreating] = useState(false);
  const [revealedSecret, setRevealedSecret] = useState<string | null>(null);
  const [testingId, setTestingId] = useState<string | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<WebhookRecord | null>(null);
  const [deleting, setDeleting] = useState(false);

  useEffect(() => {
    if (workspace) {
      setRevealedSecret(null);
      setDrawerOpen(false);
      setDeleteTarget(null);
    }
  }, [workspace]);

  useEffect(() => {
    if (!webhooksQuery.isError) return;
    notifications.show({
      id: `sdg-webhooks-error-${workspace}`,
      color: 'red',
      title: 'Could not load webhooks',
      message: String(webhooksQuery.error),
    });
  }, [webhooksQuery.isError, webhooksQuery.error, workspace]);

  function openCreateDrawer() {
    setTargetUrl('');
    setEvents(['run.completed', 'run.failed']);
    setDrawerOpen(true);
  }

  async function handleCreate() {
    if (!targetUrl.trim() || events.length === 0) return;
    setCreating(true);
    try {
      const created = await api.createWebhook(workspace, { targetUrl: targetUrl.trim(), events });
      setRevealedSecret(created.signingSecret);
      setTargetUrl('');
      setDrawerOpen(false);
      notifications.show({
        color: 'teal',
        title: 'Webhook registered',
        message: 'Copy the signing secret now — it is masked on subsequent reads.',
      });
      await queryClient.invalidateQueries({ queryKey: queryKeys.projectWebhooks(workspace) });
    } catch (e) {
      notifications.show({ color: 'red', title: 'Failed to create webhook', message: String(e) });
    } finally {
      setCreating(false);
    }
  }

  async function handleTest(id: string) {
    setTestingId(id);
    try {
      const res = await api.testWebhook(workspace, id);
      notifications.show({
        color: res.delivered ? 'teal' : 'red',
        title: res.delivered ? `Test delivered (HTTP ${res.statusCode})` : 'Test delivery failed',
        message: res.delivered
          ? `Delivery ${res.deliveryId} succeeded in ${res.durationMs} ms.`
          : (res.error ?? 'Unknown error'),
      });
    } catch (e) {
      notifications.show({ color: 'red', title: 'Test failed', message: String(e) });
    } finally {
      setTestingId(null);
    }
  }

  async function handleConfirmDelete() {
    if (!deleteTarget) return;
    setDeleting(true);
    try {
      await api.deleteWebhook(workspace, deleteTarget.webhookId);
      setDeleteTarget(null);
      notifications.show({ color: 'gray', title: 'Webhook removed', message: 'Endpoint deleted.' });
      await queryClient.invalidateQueries({ queryKey: queryKeys.projectWebhooks(workspace) });
    } catch (e) {
      notifications.show({ color: 'red', title: 'Delete failed', message: String(e) });
    } finally {
      setDeleting(false);
    }
  }

  return (
    <Stack gap="md">
      <Group justify="space-between" align="flex-start" wrap="wrap" gap="sm">
        <div style={{ flex: 1, minWidth: 240 }}>
          <Group gap={6}>
            <Webhook size={15} aria-hidden="true" />
            <Text fw={600} size="sm">
              Outbound Webhooks (HMAC-SHA256)
            </Text>
          </Group>
          <Text size="xs" c="dimmed">
            Deliveries include <Code fz="11px">X-SDG-Event</Code>, <Code fz="11px">X-SDG-Delivery</Code>,{' '}
            <Code fz="11px">X-SDG-Timestamp</Code>, and <Code fz="11px">X-SDG-Signature: sha256=…</Code> (HMAC over{' '}
            <Code fz="11px">timestamp.body</Code>), with 3 exponential-backoff retries (1s, 4s, 16s).
          </Text>
        </div>
        {canEdit && (
          <Button
            size="xs"
            color="indigo"
            leftSection={<Plus size={13} aria-hidden="true" />}
            onClick={openCreateDrawer}
          >
            Add Webhook
          </Button>
        )}
      </Group>

      {revealedSecret && (
        <Alert
          color="teal"
          variant="light"
          title="Copy your signing secret (shown once)"
          withCloseButton
          onClose={() => setRevealedSecret(null)}
        >
          <Group gap="xs" wrap="wrap">
            <Code fz="xs">{revealedSecret}</Code>
            <CopyButton value={revealedSecret}>
              {({ copied, copy }) => (
                <Button
                  size="compact-xs"
                  variant="default"
                  leftSection={copied ? <Check size={12} aria-hidden="true" /> : <Copy size={12} aria-hidden="true" />}
                  onClick={copy}
                >
                  {copied ? 'Copied' : 'Copy secret'}
                </Button>
              )}
            </CopyButton>
          </Group>
        </Alert>
      )}

      {loading ? (
        <Group justify="center" py="lg">
          <Loader size="sm" />
        </Group>
      ) : (
        <StudioLedgerTable
          ariaLabel="Configured outbound webhooks"
          isEmpty={hooks.length === 0}
          emptyContent={
            <Text size="xs" c="dimmed">
              No webhooks configured for {workspace}. Register an HTTPS endpoint to receive run, drift, or lease events.
            </Text>
          }
        >
          <Table fz="xs" verticalSpacing="xs" highlightOnHover>
            <Table.Thead>
              <Table.Tr>
                <Table.Th scope="col">Endpoint</Table.Th>
                <Table.Th scope="col">Events</Table.Th>
                <Table.Th scope="col">Secret</Table.Th>
                <Table.Th scope="col" ta="right">
                  Actions
                </Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {hooks.map((h) => (
                <Table.Tr key={h.webhookId}>
                  <Table.Td ff="monospace" style={{ wordBreak: 'break-all' }}>
                    {h.targetUrl}
                  </Table.Td>
                  <Table.Td>
                    <Group gap={4} wrap="wrap">
                      {h.events.map((ev) => (
                        <Badge key={ev} size="xs" variant="default" color="gray">
                          {ev}
                        </Badge>
                      ))}
                    </Group>
                  </Table.Td>
                  <Table.Td ff="monospace" c="dimmed">
                    {h.signingSecret}
                  </Table.Td>
                  <Table.Td ta="right">
                    {canEdit && (
                      <Group gap={4} justify="flex-end" wrap="nowrap">
                        <Tooltip label="Send signed test ping" withArrow>
                          <ActionIcon
                            size="sm"
                            variant="subtle"
                            color="gray"
                            loading={testingId === h.webhookId}
                            aria-label="Send test webhook"
                            onClick={() => void handleTest(h.webhookId)}
                          >
                            <Send size={13} aria-hidden="true" />
                          </ActionIcon>
                        </Tooltip>
                        <Tooltip label="Delete webhook" withArrow>
                          <ActionIcon
                            size="sm"
                            variant="subtle"
                            color="gray"
                            className="sdg-danger-hover"
                            aria-label="Delete webhook"
                            onClick={() => setDeleteTarget(h)}
                          >
                            <Trash2 size={13} aria-hidden="true" />
                          </ActionIcon>
                        </Tooltip>
                      </Group>
                    )}
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </StudioLedgerTable>
      )}

      <StudioDrawer
        opened={drawerOpen}
        onClose={() => setDrawerOpen(false)}
        tier="narrow"
        title="Add Outbound Webhook"
        subtitle={`Receive HMAC-SHA256 signed event deliveries for ${workspace}.`}
        icon={<Webhook size={16} aria-hidden="true" />}
        footer={
          <>
            <Button size="xs" variant="default" onClick={() => setDrawerOpen(false)}>
              Cancel
            </Button>
            <Button
              size="xs"
              color="indigo"
              leftSection={<Plus size={13} aria-hidden="true" />}
              loading={creating}
              disabled={!targetUrl.trim() || events.length === 0}
              onClick={() => void handleCreate()}
            >
              Register Webhook
            </Button>
          </>
        }
      >
        <Stack gap="sm">
          <TextInput
            size="xs"
            required
            label="Endpoint URL"
            placeholder="https://ci.example.com/hooks/sdg"
            value={targetUrl}
            onChange={(e) => setTargetUrl(e.currentTarget.value)}
          />
          <MultiSelect
            size="xs"
            required
            label="Subscribed events"
            data={WEBHOOK_EVENTS}
            value={events}
            onChange={setEvents}
          />
          <Text size="11px" c="dimmed">
            A unique signing secret will be generated and displayed once immediately after registration.
          </Text>
        </Stack>
      </StudioDrawer>

      <StudioConfirmModal
        opened={deleteTarget !== null}
        onClose={() => setDeleteTarget(null)}
        onConfirm={handleConfirmDelete}
        title="Delete Webhook?"
        description={
          <Text size="xs" c="dimmed">
            Permanently stop event deliveries to <Code fz="11px">{deleteTarget?.targetUrl}</Code>?
          </Text>
        }
        confirmLabel="Delete Webhook"
        confirmColor="red"
        loading={deleting}
      />
    </Stack>
  );
}
