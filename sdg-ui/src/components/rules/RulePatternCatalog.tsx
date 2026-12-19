import { Card, Group, SimpleGrid, Text, ThemeIcon } from '@mantine/core';
import {
  Calendar,
  EyeOff,
  GitBranch,
  GitFork,
  KeyRound,
  Link2,
  ListTree,
  Percent,
  Split,
  TrendingUp,
  Workflow,
} from 'lucide-react';
import { formatTableId, type TableDef } from '../../types';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { RULE_GUIDE_META, RuleExamplePopover } from '../RuleExamplePopover';
import type { WizardRuleKind } from './ruleOverviewSummaries';

interface RulePatternCatalogProps {
  tables: TableDef[];
  onOpenWizard: (kind: WizardRuleKind) => void;
  onOpenDrawer: (tableKey: string, sectionId: BusinessRuleSectionId) => void;
}

export function RulePatternCatalog({
  tables,
  onOpenWizard,
  onOpenDrawer,
}: RulePatternCatalogProps) {
  return (
    <div>
      <Text size="xs" fw={700} c="dimmed" tt="uppercase" mb="xs">
        Add a New Business Rule — Choose a Pattern
      </Text>
      <SimpleGrid cols={{ base: 1, sm: 2, lg: 4 }} spacing="xs">
        <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => onOpenWizard('cardinality')}>
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="indigo">
                <GitBranch size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META.cardinality.title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="cardinality" />
          </Group>
          <Text size="11px" c="dimmed">
            Vary child rows by parent value (e.g., Enterprise → 3–6 seats, Solo → 0).
          </Text>
        </Card>
        <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => onOpenWizard('lifecycle')}>
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="indigo">
                <Workflow size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META.lifecycle.title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="lifecycle" />
          </Group>
          <Text size="11px" c="dimmed">
            Linear step-by-step events with increasing dates (e.g., Created → Upgraded → Closed).
          </Text>
        </Card>
        <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => onOpenWizard('state-machine')}>
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="gray">
                <GitFork size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META['state-machine'].title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="state-machine" />
          </Group>
          <Text size="11px" c="dimmed">
            Statuses that fork or loop back (e.g., Submitted → Review → Approved / Rejected → Appealed).
          </Text>
        </Card>
        <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => onOpenWizard('split')}>
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="gray">
                <Percent size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META.splits.title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="splits" />
          </Group>
          <Text size="11px" c="dimmed">
            Make sibling rows sum to 100.00%, match a parent total, or keep Debits == Credits.
          </Text>
        </Card>
        <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => onOpenWizard('scoped-fk')}>
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="gray">
                <Link2 size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META['scoped-fk'].title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="scoped-fk" />
          </Group>
          <Text size="11px" c="dimmed">
            Don&apos;t mix customers — restrict a FK so it only picks records with the same owner (e.g. same org_id).
          </Text>
        </Card>
        <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => onOpenWizard('intervals')}>
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="orange">
                <Calendar size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META.intervals.title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="intervals" />
          </Group>
          <Text size="11px" c="dimmed">
            Conflict-free room bookings, shifts, or back-to-back effective-date windows with capacity limits.
          </Text>
        </Card>
        <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => onOpenWizard('xor')}>
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="orange">
                <Split size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META.xor.title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="xor" />
          </Group>
          <Text size="11px" c="dimmed">
            Fill only 1 column per row and leave the rest NULL (e.g., Bank Account OR Card).
          </Text>
        </Card>
        <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => onOpenWizard('unique')}>
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="gray">
                <KeyRound size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META.unique.title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="unique" />
          </Group>
          <Text size="11px" c="dimmed">
            Prevent duplicate combinations — across all rows or only under a filter (e.g., 1 ACTIVE per org).
          </Text>
        </Card>
        <Card
          withBorder
          padding="sm"
          style={{ cursor: 'pointer' }}
          onClick={() => {
            const eligible =
              tables.find(
                (t) =>
                  t.columns.filter((c) =>
                    ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE', 'DATE', 'TIMESTAMP'].includes(c.logicalType)
                  ).length >= 2
              ) ?? tables[0];
            if (eligible) {
              onOpenDrawer(formatTableId(eligible.id), 'linked-columns');
            }
          }}
        >
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="indigo">
                <Link2 size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META['linked-columns'].title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="linked-columns" />
          </Group>
          <Text size="11px" c="dimmed">
            Link numeric or date curves together (same table or parent → child, e.g., income ↔ order amount).
          </Text>
        </Card>
        <Card
          withBorder
          padding="sm"
          style={{ cursor: 'pointer' }}
          onClick={() => {
            const eligible = tables.find((t) => t.columns.filter((c) => c.nullable).length >= 2) ?? tables[0];
            if (eligible) {
              onOpenDrawer(formatTableId(eligible.id), 'null-groups');
            }
          }}
        >
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="gray">
                <EyeOff size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META['null-groups'].title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="null-groups" />
          </Group>
          <Text size="11px" c="dimmed">
            Keep optional columns all NULL together or all filled together (e.g., shipping fields when PENDING).
          </Text>
        </Card>
        <Card
          withBorder
          padding="sm"
          style={{ cursor: 'pointer' }}
          onClick={() => {
            const eligible =
              tables.find((t) =>
                t.columns.some((c) => ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE'].includes(c.logicalType))
              ) ?? tables[0];
            if (eligible) {
              onOpenDrawer(formatTableId(eligible.id), 'time-series');
            }
          }}
        >
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="gray">
                <TrendingUp size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META['time-series'].title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="time-series" />
          </Group>
          <Text size="11px" c="dimmed">
            Evolve balances, MRR, or metrics smoothly across rows per entity via AR(1) or random walk.
          </Text>
        </Card>
        <Card
          withBorder
          padding="sm"
          style={{ cursor: 'pointer' }}
          onClick={() => {
            const eligible = tables.find((t) => t.columns.length >= 2) ?? tables[0];
            if (eligible) {
              onOpenDrawer(formatTableId(eligible.id), 'cat-deps');
            }
          }}
        >
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
            <Group gap="xs" wrap="nowrap">
              <ThemeIcon size="sm" variant="light" color="gray">
                <ListTree size={13} />
              </ThemeIcon>
              <Text size="xs" fw={700}>
                {RULE_GUIDE_META['cat-deps'].title}
              </Text>
            </Group>
            <RuleExamplePopover ruleId="cat-deps" />
          </Group>
          <Text size="11px" c="dimmed">
            Pick weighted category outcomes from other columns or parent attributes (e.g., country + plan → billing).
          </Text>
        </Card>
      </SimpleGrid>
    </div>
  );
}
