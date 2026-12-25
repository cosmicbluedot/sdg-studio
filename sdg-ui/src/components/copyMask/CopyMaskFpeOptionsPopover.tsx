import {
  ActionIcon,
  Badge,
  Button,
  Group,
  NumberInput,
  Popover,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { KeyRound, Settings2 } from 'lucide-react';
import type { FpeColumnConfig, MaskStrategy } from '../../types';
import { RuleExamplePopover } from '../RuleExamplePopover';

interface CopyMaskFpeOptionsPopoverProps {
  tableFq: string;
  colName: string;
  activeStrategy: MaskStrategy;
  fpeCfg: FpeColumnConfig;
  canEditPolicy: boolean;
  onSetColumnFpe: (tableFq: string, colName: string, cfg: FpeColumnConfig | null) => void;
  onOpenTester: (strategy: MaskStrategy, cfg: FpeColumnConfig) => void;
}

export function CopyMaskFpeOptionsPopover({
  tableFq,
  colName,
  activeStrategy,
  fpeCfg,
  canEditPolicy,
  onSetColumnFpe,
  onOpenTester,
}: CopyMaskFpeOptionsPopoverProps) {
  const hasCustom = Boolean(
    fpeCfg.tweak ||
      fpeCfg.preservePrefix != null ||
      fpeCfg.preserveSuffix != null ||
      fpeCfg.minValue != null ||
      fpeCfg.maxValue != null ||
      fpeCfg.preserveCheckDigit === false
  );

  const updateFpe = (partial: Partial<FpeColumnConfig>) => {
    const next: FpeColumnConfig = { ...fpeCfg, ...partial };
    const empty =
      !next.tweak &&
      next.preservePrefix == null &&
      next.preserveSuffix == null &&
      next.minValue == null &&
      next.maxValue == null &&
      next.preserveCheckDigit !== false;
    onSetColumnFpe(tableFq, colName, empty ? null : next);
  };

  return (
    <Popover width={290} position="bottom-end" withArrow shadow="md">
      <Popover.Target>
        <Tooltip
          label={
            hasCustom ? `FPE options (tweak: ${fpeCfg.tweak || activeStrategy})` : 'Configure FPE tweak & prefix/suffix'
          }
        >
          <ActionIcon
            size="sm"
            variant={hasCustom ? 'light' : 'subtle'}
            color={hasCustom ? 'indigo' : 'gray'}
            aria-label={`Configure FPE options for ${colName}`}
          >
            <Settings2 size={13} aria-hidden="true" />
          </ActionIcon>
        </Tooltip>
      </Popover.Target>
      <Popover.Dropdown>
        <Stack gap="xs">
          <Group justify="space-between">
            <Group gap={4}>
              <Text size="xs" fw={700}>
                FPE Options · {colName}
              </Text>
              <RuleExamplePopover ruleId="fpe-masking" zIndex={460} withinPortal={false} />
            </Group>
            <Badge size="xs" color="teal" variant="light">
              Bijective
            </Badge>
          </Group>
          <TextInput
            size="xs"
            disabled={!canEditPolicy}
            label="Shared Tweak / Domain"
            description="Share one tweak across linked PK/FK columns so joins stay consistent."
            placeholder={activeStrategy}
            value={fpeCfg.tweak ?? ''}
            onChange={(e) => updateFpe({ tweak: e.currentTarget.value || null })}
          />
          {activeStrategy !== 'FPE_INTEGER' ? (
            <SimpleGrid cols={2} spacing="xs">
              <NumberInput
                size="xs"
                disabled={!canEditPolicy}
                label="Keep Prefix"
                placeholder={activeStrategy === 'FPE_CREDIT_CARD' ? '6' : '0'}
                min={0}
                max={64}
                value={fpeCfg.preservePrefix ?? ''}
                onChange={(v) => updateFpe({ preservePrefix: typeof v === 'number' ? v : null })}
              />
              <NumberInput
                size="xs"
                disabled={!canEditPolicy}
                label="Keep Suffix"
                placeholder="0"
                min={0}
                max={64}
                value={fpeCfg.preserveSuffix ?? ''}
                onChange={(v) => updateFpe({ preserveSuffix: typeof v === 'number' ? v : null })}
              />
            </SimpleGrid>
          ) : (
            <SimpleGrid cols={2} spacing="xs">
              <NumberInput
                size="xs"
                disabled={!canEditPolicy}
                label="Min Value (opt)"
                placeholder="Auto"
                value={fpeCfg.minValue ?? ''}
                onChange={(v) => updateFpe({ minValue: typeof v === 'number' ? v : null })}
              />
              <NumberInput
                size="xs"
                disabled={!canEditPolicy}
                label="Max Value (opt)"
                placeholder="Auto"
                value={fpeCfg.maxValue ?? ''}
                onChange={(v) => updateFpe({ maxValue: typeof v === 'number' ? v : null })}
              />
            </SimpleGrid>
          )}
          {(activeStrategy === 'FPE_CREDIT_CARD' || activeStrategy === 'FPE_IBAN') && (
            <Switch
              size="xs"
              color="indigo"
              disabled={!canEditPolicy}
              label={
                activeStrategy === 'FPE_CREDIT_CARD' ? 'Keep valid Luhn check digit' : 'Keep valid mod-97 check digits'
              }
              checked={fpeCfg.preserveCheckDigit ?? true}
              onChange={(e) => updateFpe({ preserveCheckDigit: e.currentTarget.checked })}
            />
          )}
          <Group justify="space-between">
            {canEditPolicy && hasCustom ? (
              <Button
                size="compact-xs"
                variant="subtle"
                color="gray"
                onClick={() => onSetColumnFpe(tableFq, colName, null)}
              >
                Reset
              </Button>
            ) : (
              <span />
            )}
            <Button
              size="compact-xs"
              variant="default"
              leftSection={<KeyRound size={11} aria-hidden="true" />}
              onClick={() => onOpenTester(activeStrategy, fpeCfg)}
            >
              Test this rule
            </Button>
          </Group>
        </Stack>
      </Popover.Dropdown>
    </Popover>
  );
}
