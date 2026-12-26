import {
  Badge,
  Button,
  Code,
  CopyButton,
  Group,
  MultiSelect,
  NumberInput,
  Paper,
  ScrollArea,
  Select,
  SimpleGrid,
  Stack,
  Tabs,
  Text,
  TextInput,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Check, Copy, Play } from 'lucide-react';
import { useState } from 'react';
import { api } from '../../api';
import type { VendOutputFormat, VendResponse } from '../../types';
import { buildVendingSnippets, formatOutputPreview, summarizeRowCounts } from './vendingHelpers';

interface VendingTryItSectionProps {
  workspace: string;
  tableOptions: string[];
  canRun: boolean;
  sampleSlug: string;
}

export function VendingTryItSection({ workspace, tableOptions, canRun, sampleSlug }: VendingTryItSectionProps) {
  const [vendRows, setVendRows] = useState<number>(1);
  const [vendFormat, setVendFormat] = useState<VendOutputFormat>('JSON');
  const [vendSeed, setVendSeed] = useState<number | ''>('');
  const [vendTables, setVendTables] = useState<string[]>([]);
  const [vendIdemKey, setVendIdemKey] = useState('');
  const [vending, setVending] = useState(false);
  const [vendResult, setVendResult] = useState<VendResponse | null>(null);

  async function handleVendNow() {
    setVending(true);
    try {
      const res = await api.vendStateless(
        workspace,
        {
          rowsPerTable: vendRows,
          seed: vendSeed === '' ? undefined : Number(vendSeed),
          subsetTables: vendTables.length > 0 ? vendTables : undefined,
          includeChildTables: true,
          format: vendFormat,
        },
        vendIdemKey || undefined
      );
      setVendResult(res);
    } catch (e) {
      notifications.show({ title: 'Vend failed', message: String(e), color: 'red' });
    } finally {
      setVending(false);
    }
  }

  const origin = typeof window !== 'undefined' ? window.location.origin : 'http://localhost:8080';
  const snippets = buildVendingSnippets(origin, workspace, sampleSlug, {
    rowsPerTable: vendRows,
    seed: vendSeed === '' ? undefined : Number(vendSeed),
    format: vendFormat,
  });
  const vendPreviewText = vendResult
    ? formatOutputPreview(vendResult.format, vendResult.tables, vendResult.formattedText, vendResult.formattedFiles)
    : '';

  return (
    <Stack gap="md">
      <Paper withBorder p="sm" radius="md">
        <Stack gap="xs">
          <Text size="xs" fw={700}>
            Interactive Stateless Vend (POST /api/v1/projects/{workspace}/vend)
          </Text>
          <SimpleGrid cols={{ base: 1, sm: 4 }} spacing="xs">
            <NumberInput
              size="xs"
              label="Rows / Table"
              min={1}
              max={1000}
              value={vendRows}
              onChange={(v) => setVendRows(typeof v === 'number' ? v : 1)}
            />
            <Select
              size="xs"
              label="Format"
              data={['JSON', 'SQL', 'CSV']}
              value={vendFormat}
              onChange={(v) => setVendFormat((v as VendOutputFormat) ?? 'JSON')}
            />
            <NumberInput
              size="xs"
              label="Seed (optional)"
              placeholder="Auto-unique"
              value={vendSeed}
              onChange={(v) => setVendSeed(typeof v === 'number' ? v : '')}
            />
            <TextInput
              size="xs"
              label="Idempotency-Key (opt)"
              placeholder="e.g. test-1"
              value={vendIdemKey}
              onChange={(e) => setVendIdemKey(e.currentTarget.value)}
            />
          </SimpleGrid>
          <MultiSelect
            size="xs"
            searchable
            clearable
            label="Subset Tables (optional — defaults to all tables)"
            data={tableOptions}
            value={vendTables}
            onChange={setVendTables}
          />
          <Group justify="flex-end">
            <Button
              size="xs"
              color="indigo"
              leftSection={<Play size={12} />}
              loading={vending}
              disabled={!canRun}
              onClick={() => void handleVendNow()}
            >
              Vend Now
            </Button>
          </Group>

          {vendResult && (
            <Stack gap={6}>
              <Group justify="space-between" gap={6} wrap="wrap">
                <Group gap={6} wrap="wrap">
                  <Badge size="xs" color="teal" variant="light">
                    {vendResult.vendId}
                  </Badge>
                  <Badge size="xs" variant="outline">
                    seed {vendResult.seed}
                  </Badge>
                  <Badge size="xs" variant="light">
                    {vendResult.durationMs} ms
                  </Badge>
                  <Badge size="xs" variant="light">
                    {summarizeRowCounts(vendResult.rowCounts)}
                  </Badge>
                  {vendResult.replayedFromIdempotencyKey && (
                    <Badge size="xs" color="gray">
                      Idempotent Replay
                    </Badge>
                  )}
                  {vendResult.truncated && (
                    <Badge size="xs" color="orange">
                      Truncated at 10k rows
                    </Badge>
                  )}
                </Group>
                <CopyButton value={vendPreviewText}>
                  {({ copied, copy }) => (
                    <Button
                      size="compact-xs"
                      variant="light"
                      color={copied ? 'teal' : 'indigo'}
                      leftSection={
                        copied ? <Check size={11} aria-hidden="true" /> : <Copy size={11} aria-hidden="true" />
                      }
                      onClick={copy}
                    >
                      {copied ? 'Copied' : `Copy ${vendResult.format}`}
                    </Button>
                  )}
                </CopyButton>
              </Group>
              <ScrollArea.Autosize mah={280} offsetScrollbars>
                <Code block fz="11px">
                  {vendPreviewText}
                </Code>
              </ScrollArea.Autosize>
            </Stack>
          )}
        </Stack>
      </Paper>

      <Tabs defaultValue="curl" variant="default">
        <Tabs.List mb="xs" className="sdg-tabs-strip">
          <Tabs.Tab value="curl">curl</Tabs.Tab>
          <Tabs.Tab value="playwright">Playwright (TS)</Tabs.Tab>
          <Tabs.Tab value="junit">JUnit 5 (Java)</Tabs.Tab>
        </Tabs.List>
        {[
          { key: 'curl', text: snippets.curl },
          { key: 'playwright', text: snippets.playwright },
          { key: 'junit', text: snippets.junit },
        ].map((item) => (
          <Tabs.Panel key={item.key} value={item.key}>
            <Stack gap={4}>
              <Group justify="flex-end">
                <CopyButton value={item.text}>
                  {({ copied, copy }) => (
                    <Button
                      size="compact-xs"
                      variant="light"
                      color={copied ? 'teal' : 'indigo'}
                      leftSection={copied ? <Check size={11} /> : <Copy size={11} />}
                      onClick={copy}
                    >
                      {copied ? 'Copied' : 'Copy'}
                    </Button>
                  )}
                </CopyButton>
              </Group>
              <Code block fz="11px">
                {item.text}
              </Code>
            </Stack>
          </Tabs.Panel>
        ))}
      </Tabs>
    </Stack>
  );
}
