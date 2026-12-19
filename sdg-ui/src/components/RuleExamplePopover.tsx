import { useEffect, useState } from 'react';
import {
  ActionIcon,
  Badge,
  Box,
  Center,
  Code,
  Group,
  Loader,
  Popover,
  Stack,
  Table,
  Text,
  Tooltip,
} from '@mantine/core';
import { Info, X } from 'lucide-react';
import {
  INVARIANT_TYPE_LABELS,
  RULE_GUIDE_META,
  type BusinessRuleGuide,
  type RuleFieldGuide,
  type RuleGuideId,
  type RuleGuideMeta,
  type RuleScenarioTable,
} from './ruleGuideMeta';

export { INVARIANT_TYPE_LABELS, RULE_GUIDE_META };
export type { BusinessRuleGuide, RuleFieldGuide, RuleGuideId, RuleGuideMeta, RuleScenarioTable };

let cachedGuides: Record<RuleGuideId, BusinessRuleGuide> | null = null;
let guidesPromise: Promise<Record<RuleGuideId, BusinessRuleGuide>> | null = null;

function loadGuides(): Promise<Record<RuleGuideId, BusinessRuleGuide>> {
  if (cachedGuides) return Promise.resolve(cachedGuides);
  if (!guidesPromise) {
    guidesPromise = import('./ruleGuidesData').then((mod) => {
      cachedGuides = mod.BUSINESS_RULE_GUIDES;
      return cachedGuides;
    });
  }
  return guidesPromise;
}

interface RuleExamplePopoverProps {
  ruleId: RuleGuideId;
  size?: 'xs' | 'sm';
  zIndex?: number;
  withinPortal?: boolean;
}

/**
 * Compact (i) info button that lazily loads the scenario-rich, 1-to-1 field-mapped
 * worked example popover only on first open, keeping 60+ KB of copy out of the main bundle.
 */
export function RuleExamplePopover({ ruleId, size = 'xs', zIndex = 450, withinPortal = true }: RuleExamplePopoverProps) {
  const [opened, setOpened] = useState(false);
  const [guides, setGuides] = useState<Record<RuleGuideId, BusinessRuleGuide> | null>(cachedGuides);
  const meta = RULE_GUIDE_META[ruleId];
  const guide = guides ? guides[ruleId] : null;

  useEffect(() => {
    if (!opened || guides) return;
    let active = true;
    void loadGuides().then((loaded) => {
      if (active) setGuides(loaded);
    });
    return () => {
      active = false;
    };
  }, [opened, guides]);

  return (
    <Popover
      opened={opened}
      onChange={setOpened}
      width={560}
      position="bottom-start"
      middlewares={{ flip: true, shift: { padding: 12 } }}
      withArrow
      shadow="md"
      withinPortal={withinPortal}
      zIndex={zIndex}
    >
      <Popover.Target>
        <Tooltip label="See scenario & field-by-field example" disabled={opened} withArrow>
          <ActionIcon
            component="span"
            role="button"
            tabIndex={0}
            size={size}
            radius="xl"
            variant={opened ? 'filled' : 'subtle'}
            color={opened ? 'indigo' : 'gray'}
            aria-label={`See example for ${meta?.title ?? ruleId}`}
            onMouseEnter={() => {
              if (!cachedGuides) void loadGuides();
            }}
            onMouseDown={(e) => {
              e.preventDefault();
              e.stopPropagation();
            }}
            onClick={(e) => {
              e.preventDefault();
              e.stopPropagation();
              setOpened((o) => !o);
            }}
            onKeyDown={(e) => {
              if (e.key === 'Enter' || e.key === ' ') {
                e.preventDefault();
                e.stopPropagation();
                setOpened((o) => !o);
              }
            }}
            style={{ cursor: 'pointer', flexShrink: 0 }}
          >
            <Info size={size === 'xs' ? 12 : 14} />
          </ActionIcon>
        </Tooltip>
      </Popover.Target>

      <Popover.Dropdown
        p={0}
        onClick={(e) => e.stopPropagation()}
        style={{
          maxWidth: '94vw',
          maxHeight: 'min(560px, calc(100dvh - 32px))',
          display: 'flex',
          flexDirection: 'column',
          overflow: 'hidden',
        }}
      >
        {!guide ? (
          <Center py="lg" px="md">
            <Group gap="xs">
              <Loader size={14} />
              <Text size="xs" c="dimmed">
                Loading example...
              </Text>
            </Group>
          </Center>
        ) : (
          <>
            <Box
              px="sm"
              py="xs"
              style={{
                flexShrink: 0,
                borderBottom: '1px solid var(--sdg-border)',
                background: 'var(--sdg-surface-subtle)',
              }}
            >
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap="xs">
                <div>
                  <Group gap={6} mb={2}>
                    <Badge size="xs" color="gray" variant="default">
                      {guide.shortBadge}
                    </Badge>
                    <Text size="xs" fw={600}>
                      {guide.exampleTitle}
                    </Text>
                  </Group>
                  <Text size="xs" c="dimmed">
                    {guide.scenario}
                  </Text>
                </div>
                <ActionIcon
                  size="xs"
                  variant="subtle"
                  color="gray"
                  aria-label="Close example"
                  onClick={() => setOpened(false)}
                >
                  <X size={13} />
                </ActionIcon>
              </Group>
            </Box>

            <Box style={{ flex: 1, minHeight: 0, overflowY: 'auto', overscrollBehavior: 'contain' }}>
              <Stack gap={6} px="sm" py="xs" style={{ borderBottom: '1px solid var(--sdg-border)' }}>
                <Text size="10px" fw={600} tt="uppercase" c="dimmed">
                  {guide.tablesLabel ?? 'Tables in this scenario'}
                </Text>
                <Stack gap={3}>
                  {guide.tables.map((t, i) => (
                    <Group key={i} gap={6} wrap="wrap" align="baseline">
                      <Code fz="11px" fw={600}>
                        {t.name}
                      </Code>
                      <Text size="11px" ff="monospace">
                        ({t.cols})
                      </Text>
                      <Text size="11px" c="dimmed">
                        — {t.role}
                      </Text>
                    </Group>
                  ))}
                </Stack>
                <Box
                  px="xs"
                  py={5}
                  style={{
                    borderRadius: 6,
                    background: 'var(--mantine-color-orange-light)',
                  }}
                >
                  <Text size="11px">
                    <strong>{guide.problemLabel ?? 'Problem without this rule:'}</strong> {guide.problem}
                  </Text>
                </Box>
              </Stack>

              <Table fz="11px" verticalSpacing={5} horizontalSpacing="sm">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Box / Field</Table.Th>
                    <Table.Th>Example Value</Table.Th>
                    <Table.Th>Why</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {guide.fields.map((f, i) => (
                    <Table.Tr key={i}>
                      <Table.Td fw={600} style={{ whiteSpace: 'nowrap' }}>
                        {f.label}
                      </Table.Td>
                      <Table.Td ff="monospace" c="indigo">
                        {f.sample}
                      </Table.Td>
                      <Table.Td c="dimmed">{f.why}</Table.Td>
                    </Table.Tr>
                  ))}
                </Table.Tbody>
              </Table>
            </Box>

            <Box
              px="sm"
              py={7}
              style={{
                flexShrink: 0,
                borderTop: '1px solid var(--sdg-border)',
                background: 'var(--mantine-color-teal-light)',
              }}
            >
              <Text size="11px">
                <strong>{guide.resultLabel ?? 'What SDG generates:'}</strong> {guide.result}
              </Text>
            </Box>
          </>
        )}
      </Popover.Dropdown>
    </Popover>
  );
}
