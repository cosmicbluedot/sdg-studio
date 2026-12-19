import { useEffect, useState } from 'react';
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
  Paper,
  Stack,
  Table,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Check, Copy, Plus, Send, Trash2, Webhook } from 'lucide-react';
import { api, type WebhookRecord } from '../api';

const WEBHOOK_EVENTS = [
  { value: 'run.completed', label: 'run.completed — Generation / migration finished' },
  { value: 'run.failed', label: 'run.failed — Generation / migration failed' },
  { value: 'schema.drift_detected', label: 'schema.drift_detected — DDL or live schema changed' },
  { value: 'lease.expired_pending_rollback', label: 'lease.expired_pending_rollback — DB-seeded lease needs rollback' },
];

export function WebhooksTab({ workspace, canEdit }: { workspace: string; canEdit: boolean }) {
  const [hooks, setHooks] = useState<WebhookRecord[]>([]);
  const [loading, setLoading] = useState(true);
  const [targetUrl, setTargetUrl] = useState('');
  const [events, setEvents] = useState<string[]>(['run.completed', 'run.failed']);
  const [creating, setCreating] = useState(false);
  const [revealedSecret, setRevealedSecret] = useState<string | null>(null);
  const [testingId, setTestingId] = useState<string | null>(null);

  async function load() {
    setLoading(true);
    try {
      setHooks(await api.listWebhooks(workspace));
    } catch (e) {
      notifications.show({ color: 'red', title: 'Could not load webhooks', message: String(e) });
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    setRevealedSecret(null);
    void load();
  }, [workspace]);

  async function handleCreate() {
    if (!targetUrl.trim() || events.length === 0) return;
    setCreating(true);
    try {
      const created = await api.createWebhook(workspace, { targetUrl: targetUrl.trim(), events });
      setRevealedSecret(created.signingSecret);
      setTargetUrl('');
      notifications.show({
        color: 'teal',
        title: 'Webhook registered',
        message: 'Copy the signing secret now — it is masked on subsequent reads.',
      });
      await load();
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
        message: res.delivered ? `Delivery ${res.deliveryId} succeeded in ${res.durationMs} ms.` : (res.error ?? 'Unknown error'),
      });
    } catch (e) {
      notifications.show({ color: 'red', title: 'Test failed', message: String(e) });
    } finally {
      setTestingId(null);
    }
  }

  async function handleDelete(id: string) {
    try {
      await api.deleteWebhook(workspace, id);
      notifications.show({ color: 'gray', title: 'Webhook removed', message: 'Endpoint deleted.' });
      await load();
    } catch (e) {
      notifications.show({ color: 'red', title: 'Delete failed', message: String(e) });
    }
  }

  return (
    <Stack gap="md">
      <Group justify="space-between" align="flex-start" wrap="wrap" gap="xs">
        <div>
          <Group gap={6}>
            <Webhook size={15} />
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
      </Group>

      {revealedSecret && (
        <Alert color="teal" variant="light" title="Copy your signing secret (shown once)" withCloseButton onClose={() => setRevealedSecret(null)}>
          <Group gap="xs" wrap="wrap">
            <Code fz="xs">{revealedSecret}</Code>
            <CopyButton value={revealedSecret}>
              {({ copied, copy }) => (
                <Button size="compact-xs" variant="default" leftSection={copied ? <Check size={12} /> : <Copy size={12} />} onClick={copy}>
                  {copied ? 'Copied' : 'Copy secret'}
                </Button>
              )}
            </CopyButton>
          </Group>
        </Alert>
      )}

      {canEdit && (
        <Paper withBorder p="sm" radius="md">
          <Group align="flex-end" wrap="wrap" gap="sm">
            <TextInput
              style={{ flex: 2, minWidth: 240 }}
              size="xs"
              label="Endpoint URL"
              placeholder="https://ci.example.com/hooks/sdg"
              value={targetUrl}
              onChange={(e) => setTargetUrl(e.currentTarget.value)}
            />
            <MultiSelect
              style={{ flex: 2, minWidth: 240 }}
              size="xs"
              label="Subscribed events"
              data={WEBHOOK_EVENTS}
              value={events}
              onChange={setEvents}
            />
            <Button
              size="xs"
              color="indigo"
              leftSection={<Plus size={13} />}
              loading={creating}
              disabled={!targetUrl.trim() || events.length === 0}
              onClick={() => void handleCreate()}
            >
              Add Webhook
            </Button>
          </Group>
        </Paper>
      )}

      {loading ? (
        <Group justify="center" py="lg">
          <Loader size="sm" />
        </Group>
      ) : hooks.length === 0 ? (
        <Text size="xs" c="dimmed" ta="center" py="lg">
          No webhooks configured for {workspace}. Add an HTTPS endpoint above to receive run, drift, or lease events.
        </Text>
      ) : (
        <Table withTableBorder fz="xs" verticalSpacing="xs">
          <Table.Thead>
            <Table.Tr>
              <Table.Th>Endpoint</Table.Th>
              <Table.Th>Events</Table.Th>
              <Table.Th>Secret</Table.Th>
              <Table.Th ta="right">Actions</Table.Th>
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
                          <Send size={13} />
                        </ActionIcon>
                      </Tooltip>
                      <Tooltip label="Delete webhook" withArrow>
                        <ActionIcon
                          size="sm"
                          variant="subtle"
                          color="gray"
                          className="sdg-danger-hover"
                          aria-label="Delete webhook"
                          onClick={() => void handleDelete(h.webhookId)}
                        >
                          <Trash2 size={13} />
                        </ActionIcon>
                      </Tooltip>
                    </Group>
                  )}
                </Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      )}
    </Stack>
  );
}
