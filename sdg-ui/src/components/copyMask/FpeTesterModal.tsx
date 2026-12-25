import {
  Alert,
  Badge,
  Button,
  Group,
  NumberInput,
  ScrollArea,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Table,
  Text,
  Textarea,
  TextInput,
} from '@mantine/core';
import { AlertTriangle, KeyRound, Play, ShieldCheck } from 'lucide-react';
import { useEffect, useState } from 'react';
import { api } from '../../api';
import type { FpeColumnConfig, FpePreviewResponse, MaskStrategy } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { StudioDrawer } from '../ui';
import { isFpeStrategy, MASK_STRATEGIES } from './copyMaskConstants';

interface FpeTesterModalProps {
  opened: boolean;
  workspace: string;
  seed: number;
  maskSecret: string;
  initialStrategy?: MaskStrategy;
  initialConfig?: FpeColumnConfig | null;
  onClose: () => void;
}

function defaultSamplesFor(strategy: MaskStrategy): string {
  switch (strategy) {
    case 'FPE_CREDIT_CARD':
      return '4111-1111-1111-1111\n4242-4242-4242-4242\n5555-5555-5555-4444';
    case 'FPE_SSN':
      return '123-45-6789\n234-56-7890\n345-67-8901';
    case 'FPE_IBAN':
      return 'DE89 3704 0044 0532 0130 00\nGB82 WEST 1234 5698 7654 32';
    case 'FPE_INTEGER':
      return '1001\n1002\n1042\n9876';
    default:
      return 'ACC-0048291\nACC-0048292\nCust-AbC-90210';
  }
}

export function FpeTesterModal({
  opened,
  workspace,
  seed,
  maskSecret,
  initialStrategy = 'FPE_FORMAT',
  initialConfig = null,
  onClose,
}: FpeTesterModalProps) {
  const [strategy, setStrategy] = useState<MaskStrategy>(initialStrategy);
  const [cfg, setCfg] = useState<FpeColumnConfig>(initialConfig ?? {});
  const [samplesText, setSamplesText] = useState(() => defaultSamplesFor(initialStrategy));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<FpePreviewResponse | null>(null);

  useEffect(() => {
    if (opened) {
      setStrategy(initialStrategy);
      setCfg(initialConfig ?? {});
      setSamplesText(defaultSamplesFor(initialStrategy));
      setResult(null);
      setError(null);
    }
  }, [opened, initialStrategy, initialConfig]);

  async function handleRun() {
    const samples = samplesText
      .split(/\r?\n/)
      .map((s) => s.trim())
      .filter((s) => s.length > 0);
    if (samples.length === 0) {
      setError('Enter at least one sample value (one per line).');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      const res = await api.previewFpe(workspace, {
        strategy,
        fpeConfig: isFpeStrategy(strategy) ? cfg : null,
        samples,
        seed,
        maskSecret: maskSecret || undefined,
      });
      setResult(res);
    } catch (e) {
      setError(String(e));
    } finally {
      setBusy(false);
    }
  }

  const fpe = isFpeStrategy(strategy);

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="narrow"
      title={
        <Group gap="xs" wrap="nowrap">
          <Text fw={700} size="sm">
            Deterministic FPE &amp; Masking Sandbox
          </Text>
          <RuleExamplePopover ruleId="fpe-masking" size="sm" />
        </Group>
      }
      icon={<KeyRound size={16} color="var(--mantine-color-teal-6)" aria-hidden="true" />}
      badge={
        <Badge size="xs" color="teal" variant="light">
          In-Memory Only
        </Badge>
      }
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Close
          </Button>
          <Button
            size="xs"
            color="indigo"
            loading={busy}
            leftSection={<Play size={13} aria-hidden="true" />}
            onClick={() => void handleRun()}
          >
            Run Preview
          </Button>
        </>
      }
    >
      <Stack gap="sm">
        <Text size="xs" c="dimmed">
          Verify format preservation, Luhn / IBAN check digits, tweak isolation, and exact encrypt → decrypt round-trip
          using your active seed ({seed}) and session salt. Sample values are never stored or logged.
        </Text>

        <Select
          size="xs"
          label="Masking Strategy"
          searchable
          maxDropdownHeight={300}
          nothingFoundMessage="No matching strategy"
          data={MASK_STRATEGIES}
          value={strategy}
          onChange={(v) => {
            if (!v) return;
            const next = v as MaskStrategy;
            setStrategy(next);
            setSamplesText(defaultSamplesFor(next));
            setResult(null);
          }}
        />

        {fpe && (
          <Stack gap="xs">
            <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
              <TextInput
                size="xs"
                label="Tweak / Domain (opt)"
                placeholder={strategy}
                value={cfg.tweak ?? ''}
                onChange={(e) => setCfg((c) => ({ ...c, tweak: e.currentTarget.value || null }))}
              />
              {strategy !== 'FPE_INTEGER' ? (
                <>
                  <NumberInput
                    size="xs"
                    label="Keep Prefix"
                    placeholder={strategy === 'FPE_CREDIT_CARD' ? '6 (BIN)' : '0'}
                    min={0}
                    max={64}
                    value={cfg.preservePrefix ?? ''}
                    onChange={(v) => setCfg((c) => ({ ...c, preservePrefix: typeof v === 'number' ? v : null }))}
                  />
                  <NumberInput
                    size="xs"
                    label="Keep Suffix"
                    placeholder="0"
                    min={0}
                    max={64}
                    value={cfg.preserveSuffix ?? ''}
                    onChange={(v) => setCfg((c) => ({ ...c, preserveSuffix: typeof v === 'number' ? v : null }))}
                  />
                </>
              ) : (
                <>
                  <NumberInput
                    size="xs"
                    label="Min Value (opt)"
                    placeholder="Preserve digits"
                    value={cfg.minValue ?? ''}
                    onChange={(v) => setCfg((c) => ({ ...c, minValue: typeof v === 'number' ? v : null }))}
                  />
                  <NumberInput
                    size="xs"
                    label="Max Value (opt)"
                    placeholder="Preserve digits"
                    value={cfg.maxValue ?? ''}
                    onChange={(v) => setCfg((c) => ({ ...c, maxValue: typeof v === 'number' ? v : null }))}
                  />
                </>
              )}
            </SimpleGrid>
            {(strategy === 'FPE_CREDIT_CARD' || strategy === 'FPE_IBAN') && (
              <Switch
                size="xs"
                color="indigo"
                label={
                  strategy === 'FPE_CREDIT_CARD'
                    ? 'Recompute valid Luhn check digit'
                    : 'Recompute valid ISO 7064 mod-97 check digits'
                }
                checked={cfg.preserveCheckDigit ?? true}
                onChange={(e) => setCfg((c) => ({ ...c, preserveCheckDigit: e.currentTarget.checked }))}
              />
            )}
          </Stack>
        )}

        <Textarea
          size="xs"
          label="Sample Inputs (one per line, max 50)"
          autosize
          minRows={3}
          maxRows={6}
          styles={{ input: { fontFamily: 'monospace', fontSize: 12 } }}
          value={samplesText}
          onChange={(e) => setSamplesText(e.currentTarget.value)}
        />

        {error && (
          <Alert color="red" icon={<AlertTriangle size={14} />} py={6} role="alert">
            <Text size="xs">{error}</Text>
          </Alert>
        )}

        {result && (
          <Stack gap="xs">
            <Group gap={6} wrap="wrap">
              <Badge size="xs" color={result.reversible ? 'teal' : 'gray'} variant="light">
                {result.reversible ? 'Reversible bijection' : 'One-way HMAC'}
              </Badge>
              {result.effectiveTweak && (
                <Badge size="xs" color="indigo" variant="outline">
                  Tweak: {result.effectiveTweak}
                </Badge>
              )}
              <Badge
                size="xs"
                color={result.collisionFreeInSample ? 'teal' : 'red'}
                variant="light"
                leftSection={<ShieldCheck size={11} />}
              >
                {result.collisionFreeInSample ? '0 collisions in sample' : 'Collision detected'}
              </Badge>
            </Group>
            <ScrollArea.Autosize mah={240} offsetScrollbars>
              <Table striped withTableBorder fz="xs" verticalSpacing={4}>
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Original</Table.Th>
                    <Table.Th>Masked</Table.Th>
                    {result.reversible && <Table.Th>Decrypted</Table.Th>}
                    <Table.Th>Checks</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {withStableKeys(result.rows, (r) => `${r.original}|${r.masked ?? ''}`).map(({ item: r, key }) => (
                    <Table.Tr key={key}>
                      <Table.Td ff="monospace" fz="11px">
                        {r.original}
                      </Table.Td>
                      <Table.Td ff="monospace" fz="11px" fw={600} c="teal">
                        {r.masked ?? 'NULL'}
                      </Table.Td>
                      {result.reversible && (
                        <Table.Td ff="monospace" fz="11px">
                          {r.decrypted ?? 'NULL'}
                        </Table.Td>
                      )}
                      <Table.Td>
                        <Group gap={4}>
                          {r.formatPreserved && (
                            <Badge size="xs" variant="light" color="indigo">
                              Format ✓
                            </Badge>
                          )}
                          {result.reversible && (
                            <Badge size="xs" variant="light" color={r.roundTripOk ? 'teal' : 'orange'}>
                              {r.roundTripOk ? 'Round-trip ✓' : 'Check input'}
                            </Badge>
                          )}
                          {r.luhnValid != null && (
                            <Badge size="xs" variant="light" color={r.luhnValid ? 'teal' : 'red'}>
                              {r.luhnValid ? 'Luhn ✓' : 'Luhn ✗'}
                            </Badge>
                          )}
                          {r.ibanValid != null && (
                            <Badge size="xs" variant="light" color={r.ibanValid ? 'teal' : 'red'}>
                              {r.ibanValid ? 'IBAN ✓' : 'IBAN ✗'}
                            </Badge>
                          )}
                        </Group>
                      </Table.Td>
                    </Table.Tr>
                  ))}
                </Table.Tbody>
              </Table>
            </ScrollArea.Autosize>
          </Stack>
        )}
      </Stack>
    </StudioDrawer>
  );
}
