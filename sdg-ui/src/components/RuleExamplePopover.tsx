import { useState } from 'react';
import {
  ActionIcon,
  Badge,
  Box,
  Code,
  Group,
  Popover,
  Stack,
  Table,
  Text,
  Tooltip,
} from '@mantine/core';
import { Info, X } from 'lucide-react';
import type { BusinessInvariantType } from '../types';

export type RuleGuideId =
  | 'cardinality'
  | 'lifecycle'
  | 'state-machine'
  | 'splits'
  | 'scoped-fk'
  | 'intervals'
  | 'xor'
  | 'unique'
  | 'row-rules'
  | 'linked-columns'
  | 'null-groups'
  | 'time-series'
  | 'cat-deps'
  | 'hierarchy';

export interface RuleScenarioTable {
  name: string;
  cols: string;
  role: string;
}

export interface RuleFieldGuide {
  label: string;
  sample: string;
  why: string;
}

export interface BusinessRuleGuide {
  id: RuleGuideId;
  title: string;
  shortBadge: string;
  color: string;
  summary: string;
  exampleTitle: string;
  scenario: string;
  tables: RuleScenarioTable[];
  problem: string;
  fields: RuleFieldGuide[];
  result: string;
}

export const BUSINESS_RULE_GUIDES: Record<RuleGuideId, BusinessRuleGuide> = {
  cardinality: {
    id: 'cardinality',
    title: 'Child Row Count (By Parent)',
    shortBadge: 'Child Count',
    color: 'indigo',
    summary:
      'Generate a different number of child rows depending on a value in the parent row (unmatched parents get 0 rows).',
    exampleTitle: 'Scenario: SaaS Plans & Team Seats',
    scenario:
      'You run a B2B SaaS app where larger plans include extra team seats, while solo accounts should have zero extra seats.',
    tables: [
      { name: 'organizations', cols: 'org_id, plan_tier (ENTERPRISE / TEAM / SOLO)', role: 'Parent table' },
      { name: 'workspace_seats', cols: 'seat_id, org_id → organizations, seat_role', role: 'Child table (add rule here)' },
    ],
    problem:
      'A normal fixed "1–4 rows per parent" setting would wrongly create team seats for SOLO accounts.',
    fields: [
      { label: 'Rule Name', sample: 'Enterprise gets 3–6 seats', why: 'Label shown in the rules list & Quality Report.' },
      { label: 'When parent row matches', sample: 'plan_tier = ENTERPRISE', why: 'Parent column condition checked before picking a row count.' },
      { label: 'Min / Max Child Rows', sample: '3 to 6', why: 'Range of child rows created for each matching parent.' },
      { label: 'Set Child Column (opt)', sample: 'seat_role = COLLABORATOR', why: 'Optionally force a column value on rows created by this rule.' },
    ],
    result: 'Every ENTERPRISE org gets 3–6 seat rows, TEAM gets 2, and SOLO gets 0 seats.',
  },
  lifecycle: {
    id: 'lifecycle',
    title: 'Step-by-Step History',
    shortBadge: 'Step History',
    color: 'teal',
    summary:
      'Create an ordered timeline of events per parent where every step runs top-to-bottom with increasing sequence numbers and dates.',
    exampleTitle: 'Scenario: Subscription Audit Timeline',
    scenario:
      'Every customer organization has an event log tracking its subscription from signup through upgrades to cancellation.',
    tables: [
      { name: 'organizations', cols: 'org_id, created_date, account_status', role: 'Parent table' },
      { name: 'subscription_events', cols: 'event_id, org_id, event_seq, event_type, event_date', role: 'History table (add rule here)' },
    ],
    problem:
      'Random generation could emit CLOSED before CREATED, or put an UPGRADED event earlier than the signup date.',
    fields: [
      { label: 'Parent Table', sample: 'public.organizations', why: 'Each row here gets its own ordered timeline.' },
      { label: 'Sequence # Column (opt)', sample: 'event_seq', why: 'Auto-fills 1, 2, 3… in chronological step order.' },
      { label: 'Event Date Column (opt)', sample: 'event_date', why: 'Auto-fills increasing dates from step to step.' },
      { label: 'Start Dates From', sample: 'Start from organizations.created_date', why: 'Anchor date for Step 1 (blank = run date).' },
      { label: 'Steps (Top-to-Bottom)', sample: '1× CREATED → 0–3× UPGRADED → 1× CLOSED', why: 'Ordered steps, counts, day gaps, and column values.' },
    ],
    result: 'Org #101: #1 CREATED (Jan 5) → #2 UPGRADED (Mar 12) → #3 CLOSED (Aug 4) — strictly ordered.',
  },
  'state-machine': {
    id: 'state-machine',
    title: 'Workflow with Branches & Loops',
    shortBadge: 'Branching Flow',
    color: 'lime',
    summary:
      'Model real workflows where records fork into different paths (Approve vs Reject) or loop back (Appeal → Review) using weights and rules.',
    exampleTitle: 'Scenario: Insurance Claim Review Workflow',
    scenario:
      'Claims do not follow one straight line — after review, most are approved and paid, while some are rejected and may be appealed back into review.',
    tables: [
      { name: 'claims', cols: 'claim_id, claim_amount, filed_date', role: 'Parent table' },
      { name: 'claim_events', cols: 'event_id, claim_id, event_seq, status, event_date', role: 'Workflow table (add rule here)' },
    ],
    problem:
      'A linear Step-by-Step History cannot branch into mutually exclusive paths (APPROVED vs REJECTED) or loop back (APPEALED → IN_REVIEW).',
    fields: [
      { label: 'Status Column', sample: 'status', why: 'Column where SDG writes each step’s workflow status.' },
      { label: 'Sequence # / Event Date (opt)', sample: 'event_seq, event_date', why: 'Auto-numbers 1, 2, 3… and advances dates monotonically.' },
      { label: 'Starting Status', sample: 'SUBMITTED', why: 'Every parent’s workflow begins in this status.' },
      { label: 'Start Dates From', sample: 'Start from claims.filed_date', why: 'Date the workflow begins for each parent.' },
      { label: 'Max Events / Max Retries', sample: '12 steps · max 2 repeats per status', why: 'Safety caps so retry loops always finish cleanly.' },
      { label: 'Statuses & Weighted Branches', sample: 'IN_REVIEW → APPROVED (70) / REJECTED (30)', why: 'Define outcomes, relative weights, and optional parent guards.' },
    ],
    result: 'Claim #1: SUBMITTED → IN_REVIEW → APPROVED. Claim #2: SUBMITTED → IN_REVIEW → REJECTED → APPEALED → IN_REVIEW → APPROVED.',
  },
  splits: {
    id: 'splits',
    title: 'Add Up to an Exact Total',
    shortBadge: 'Exact Total',
    color: 'violet',
    summary:
      'Make sibling rows for the same parent sum to an exact number (like 100.00% or an invoice amount) or keep Debits equal to Credits.',
    exampleTitle: 'Scenario: Department Cost-Center Budget Split',
    scenario:
      'Every company splits its monthly bill across 2–4 cost centers, and accounting requires the percentages to sum to 100.00% exactly.',
    tables: [
      { name: 'organizations', cols: 'org_id, org_name', role: 'Parent table' },
      { name: 'cost_allocations', cols: 'alloc_id, org_id, cost_center, allocation_pct', role: 'Child split table (add rule here)' },
    ],
    problem:
      'Generating random numbers between 1 and 100 gives totals like 143.20% or 78.91%, which fail accounting validation.',
    fields: [
      { label: 'Rule Name', sample: 'Allocations sum to 100%', why: 'Friendly label for the rules overview & Quality Report.' },
      { label: 'How Should Numbers Add Up?', sample: 'Split to Exact Total (or Debits = Credits)', why: 'Choose an exact target sum OR balanced Debit = Credit pairs.' },
      { label: 'Number Column to Split', sample: 'allocation_pct', why: 'Numeric column SDG partitions across the parent’s child rows.' },
      { label: 'Exact Total per Parent', sample: '100', why: 'Target sum that all sibling rows for one parent must equal.' },
      { label: 'Or Match a Parent Column Total', sample: 'Match invoices.total_amount', why: 'Optionally match each parent row’s own numeric total instead of a fixed number.' },
    ],
    result: 'Org #101 gets 3 rows: 42.50% + 31.25% + 26.25% = exact 100.00% (0.00 rounding drift).',
  },
  'scoped-fk': {
    id: 'scoped-fk',
    title: 'Keep Within Same Owner / Tenant',
    shortBadge: 'Same Owner',
    color: 'grape',
    summary:
      'Stop cross-customer data leaks: restrict a foreign key to only pick records belonging to the exact same org, tenant, or customer.',
    exampleTitle: 'Scenario: Multi-Tenant Payouts & Bank Accounts',
    scenario:
      'You have a multi-tenant billing platform where each company owns its own bank accounts, and payouts reference both the company and a bank account.',
    tables: [
      { name: 'organizations', cols: 'org_id, org_name', role: 'Owner / tenant table' },
      { name: 'bank_accounts', cols: 'account_id, org_id → organizations, iban', role: 'Target table (each account has an owner org_id)' },
      { name: 'settlements', cols: 'settlement_id, org_id, bank_account_id → bank_accounts', role: 'Child table (add rule here)' },
    ],
    problem:
      'SQL Foreign Keys only check that bank_account_id exists — so without this rule, SDG could pair Org #12’s settlement with Org #99’s bank account!',
    fields: [
      { label: 'Rule Name', sample: 'Same-org bank account', why: 'Friendly label shown in the overview & Quality Report.' },
      { label: 'Foreign Key Column to Restrict', sample: 'bank_account_id → bank_accounts', why: 'The FK that must only pick same-owner target rows.' },
      { label: 'Owner Column on Target Table', sample: 'org_id (on bank_accounts)', why: 'Column on the referenced table that identifies its owner.' },
      { label: 'Matching Owner Column on This Table', sample: 'org_id (on settlements)', why: 'Column on this table holding the owner to match against.' },
      { label: 'If Owner Has No Matching Record', sample: 'Leave NULL (if nullable)', why: 'Fallback when an org has 0 bank accounts (NULL, fallback, or fail run).' },
    ],
    result: 'Every settlement for Org #12 only picks from Org #12’s own bank accounts — 0 cross-tenant leaks.',
  },
  intervals: {
    id: 'intervals',
    title: 'No Double-Booking (Date Ranges)',
    shortBadge: 'No Overlap',
    color: 'yellow',
    summary:
      'Schedule conflict-free start/end date ranges per room, employee, or resource — with optional capacity limits and blackout holidays.',
    exampleTitle: 'Scenario: Hotel Room Reservations',
    scenario:
      'A hotel has multiple rooms, and each room gets several guest stays over the year — no two guests can stay in the same room on overlapping dates.',
    tables: [
      { name: 'rooms', cols: 'room_id, room_number, open_date', role: 'Parent resource table' },
      { name: 'bookings', cols: 'booking_id, room_id → rooms, check_in_date, check_out_date', role: 'Schedule table (add rule here)' },
    ],
    problem:
      'Random start/end dates cause overlapping stays like Room #101 booked Jun 2–6 and Jun 4–8 at the same time.',
    fields: [
      { label: 'Start / End Date Columns', sample: 'check_in_date, check_out_date', why: 'Columns where SDG writes each scheduled range’s start & end.' },
      { label: 'Earliest Start Date', sample: 'Start from rooms.open_date', why: 'First booking starts on or after this anchor date.' },
      { label: 'No Overlap Per (opt)', sample: 'room_id', why: 'Prevents overlaps separately per room (blank = per parent).' },
      { label: 'Min / Max Duration & Gap (days)', sample: '2–5d stay · 1–4d gap', why: 'Length of each range and free days before the next range.' },
      { label: 'Max Allowed at Same Time', sample: '1', why: '1 = strictly no overlap; 2 = e.g. shared desk with 2 simultaneous spots.' },
      { label: 'Back-to-back / Business Days / Blackouts', sample: 'Off · Off · 2026-07-04', why: 'Zero-gap windows (rate tables), Mon–Fri snapping, or holiday skip dates.' },
    ],
    result: 'Room #101 gets Jun 2–5, Jun 7–10, Jun 13–17 — 0 double-bookings across all rooms.',
  },
  xor: {
    id: 'xor',
    title: 'Fill Only One Column (Either / Or)',
    shortBadge: 'Either / Or',
    color: 'orange',
    summary:
      'Populate one nullable column on each row and force the other chosen columns to NULL (e.g., Bank Account OR Credit Card, never both).',
    exampleTitle: 'Scenario: Payment Method Choice (ACH vs Card)',
    scenario:
      'A payment table supports two rails — ACH bank transfer or corporate card — stored as two nullable foreign keys on the same row.',
    tables: [
      { name: 'bank_accounts / payment_cards', cols: 'account_id / card_id', role: 'Two alternate funding tables' },
      { name: 'settlements', cols: 'settlement_id, bank_account_id (NULL), card_id (NULL)', role: 'Child table (add rule here)' },
    ],
    problem:
      'By default SDG fills both nullable FKs on the same row (or leaves both NULL), creating an illegal payment with two funding sources.',
    fields: [
      { label: 'Rule Name', sample: 'Bank Account OR Card', why: 'Friendly label for this Either / Or choice.' },
      { label: 'Nullable Columns to Choose Between (2+)', sample: 'bank_account_id, card_id', why: 'SDG fills 1 column per row and forces the rest to NULL.' },
      { label: 'Must Fill Exactly One (Required)', sample: 'On', why: 'On = always fill 1; Off = allow all selected columns to be NULL sometimes.' },
    ],
    result: 'Row 1: bank_account_id=42, card_id=NULL. Row 2: bank_account_id=NULL, card_id=9.',
  },
  unique: {
    id: 'unique',
    title: 'No Duplicate Values',
    shortBadge: 'No Duplicates',
    color: 'cyan',
    summary:
      'Prevent duplicate column combinations — across all rows or only when a row filter matches (e.g., at most 1 ACTIVE row per org).',
    exampleTitle: 'Scenario: One Active Entitlement per Feature',
    scenario:
      'An organization can have historical EXPIRED rows for the same feature (e.g., SSO), but can only have ONE ACTIVE entitlement per feature at a time.',
    tables: [
      { name: 'organizations', cols: 'org_id, org_name', role: 'Parent table' },
      { name: 'entitlements', cols: 'ent_id, org_id, feature_module, status (ACTIVE / EXPIRED)', role: 'Child table (add rule here)' },
    ],
    problem:
      'A regular SQL UNIQUE(org_id, feature_module) blocks expired history, while no constraint allows two ACTIVE rows for the same feature.',
    fields: [
      { label: 'Rule Name', sample: 'One ACTIVE per org + module', why: 'Friendly label shown in the rules overview & Quality Report.' },
      { label: 'Columns That Cannot Repeat Together', sample: 'org_id, feature_module', why: 'The key columns that must stay unique.' },
      { label: 'Only Apply When Row Matches (opt)', sample: 'status = ACTIVE', why: 'Leave blank to apply to all rows, or filter to ACTIVE rows only.' },
    ],
    result: 'Org #101 can have 2 EXPIRED SSO rows, but strictly at most 1 ACTIVE SSO row.',
  },
  'row-rules': {
    id: 'row-rules',
    title: 'Row Must Pass a Check',
    shortBadge: 'Row Check',
    color: 'pink',
    summary:
      'Enforce a custom business condition on every generated row (SDG automatically retries any candidate row that violates it).',
    exampleTitle: 'Scenario: Strictly Positive Settlement Amounts',
    scenario:
      'Your ledger forbids zero or negative settlement payouts, or requires a discount column to stay strictly below the subtotal.',
    tables: [
      { name: 'settlements', cols: 'settlement_id, amount, fee_amount', role: 'Target table (add rule here)' },
    ],
    problem:
      'Random numeric ranges or edge-case injection can produce 0.00 or negative amounts that violate downstream API checks.',
    fields: [
      { label: 'Rule Name', sample: 'Amount must be positive', why: 'Friendly label shown in the overview & Quality Report.' },
      { label: 'Every Generated Row Must Satisfy', sample: 'amount > 0', why: 'Condition verified on every row during generation.' },
    ],
    result: '100% of generated settlement rows satisfy amount > 0 with 0 violations.',
  },
  'linked-columns': {
    id: 'linked-columns',
    title: 'Linked Columns (Move Together)',
    shortBadge: 'Linked Stats',
    color: 'indigo',
    summary:
      'Keep numeric or date columns moving together realistically — within the same table or linked to a parent table — while preserving each column’s own curve shape.',
    exampleTitle: 'Scenario: Customer Income, Credit Score & Loan Interest Rate',
    scenario:
      'Higher-income customers tend to place larger loans, and borrowers with higher credit scores get lower interest rates. Repeat orders from the same customer also stay near their personal spending habit.',
    tables: [
      { name: 'customers', cols: 'customer_id, annual_income (skewed)', role: 'Parent table (optional)' },
      { name: 'loans', cols: 'loan_id, customer_id, credit_score (bell), interest_rate (skewed)', role: 'Child table (add rule here)' },
    ],
    problem:
      'If each column uses its own curve independently, SDG can generate an 820 credit score paying 24% interest, or a $25k income customer taking a $500k loan.',
    fields: [
      { label: 'Rule Name', sample: 'Credit vs Rate & Income', why: 'Label shown in the rules overview & Statistical Fidelity report.' },
      { label: 'Columns on This Table', sample: 'credit_score, interest_rate', why: 'Local numeric or date columns sampled together.' },
      { label: 'Parent Columns (optional)', sample: 'customers.annual_income', why: 'Already-generated parent columns that influence this table’s values.' },
      { label: 'How Strongly They Move Together', sample: 'credit_score ↔ interest_rate = -0.75', why: '+1 = always high together, 0 = independent, -1 = opposite.' },
      { label: 'Repeat-Customer Consistency (opt)', sample: '60%', why: 'Keeps multiple rows for the same parent clustered near a consistent habit.' },
    ],
    result: 'Every column keeps its exact curve, credit_score and interest_rate move cleanly opposite (-0.75), and wealthier customers get larger loans — automatically verified in the Quality Report.',
  },
  hierarchy: {
    id: 'hierarchy',
    title: 'Org Chart / Tree Depth Limit',
    shortBadge: 'Tree Depth',
    color: 'blue',
    summary:
      'Keep self-referencing parent-child hierarchies shallow and loop-free (e.g., subsidiary companies or manager org charts).',
    exampleTitle: 'Scenario: Company Subsidiary Tree',
    scenario:
      'Organizations can have a parent_org_id pointing to a holding company, and reporting queries require the tree to be at most 4 levels deep with no cycles.',
    tables: [
      { name: 'organizations', cols: 'org_id, parent_org_id → organizations(org_id)', role: 'Self-referencing table (add rule here)' },
    ],
    problem:
      'Unbounded self-referencing FKs can build 20-level deep chains or circular loops that break recursive SQL CTEs.',
    fields: [
      { label: 'Max Tree Depth', sample: '4', why: 'Maximum levels from top-level root down to deepest leaf.' },
      { label: 'Top-Level Root Chance (%)', sample: '10%', why: 'Percentage of rows that start a new top-level root (parent_org_id = NULL).' },
    ],
    result: 'Clean acyclic org hierarchy with ~10% top-level parents and maximum depth ≤ 4.',
  },
  'null-groups': {
    id: 'null-groups',
    title: 'Blank Together (Null Groups)',
    shortBadge: 'Blank Together',
    color: 'gray',
    summary:
      'Ensure a group of 2+ optional columns are either all NULL together or all filled together — at a fixed rate or whenever a condition is true.',
    exampleTitle: 'Scenario: Order Shipping Details',
    scenario:
      'An order either has not shipped yet (so shipped_at, carrier, and tracking_number are all NULL) or has shipped (all three must be populated).',
    tables: [
      { name: 'orders', cols: 'order_id, status, shipped_at, carrier, tracking_number', role: 'Order table (add rule here)' },
    ],
    problem:
      'Independent per-column null rates produce broken rows like a PENDING order with a tracking number or a SHIPPED order with no carrier.',
    fields: [
      { label: 'Nullable Columns (pick 2+)', sample: 'shipped_at, carrier, tracking_number', why: 'Columns locked into an all-or-nothing blank group.' },
      { label: 'Optional Condition', sample: 'status = PENDING', why: 'Leave blank for random correlated nulls, or pick a guard.' },
      { label: 'Blank-Together Chance', sample: '100%', why: 'Probability all columns are NULL when the condition matches.' },
      { label: 'Require all filled when false', sample: 'ON', why: 'Automatically fills any stray NULLs on SHIPPED/DELIVERED orders.' },
    ],
    result: '100% of PENDING orders have all 3 shipping fields NULL; 100% of shipped orders have all 3 populated.',
  },
  'time-series': {
    id: 'time-series',
    title: 'Time-Series Drift (AR(1))',
    shortBadge: 'Time Drift',
    color: 'cyan',
    summary:
      'Evolve a numeric column smoothly from row to row per parent or entity using AR(1) autocorrelation or a random walk with optional drift and shocks.',
    exampleTitle: 'Scenario: Monthly Account Balances',
    scenario:
      'Each customer account gets 12 monthly ledger snapshots where the balance moves smoothly upward or downward from the prior month instead of jumping wildly.',
    tables: [
      { name: 'accounts', cols: 'account_id, opening_balance', role: 'Parent table' },
      { name: 'balance_snapshots', cols: 'snap_id, account_id, snap_month, balance', role: 'Snapshot table (add rule here)' },
    ],
    problem:
      'Independent range sampling jumps randomly between $100 and $9,500 every month, breaking anomaly detectors and forecasting tests.',
    fields: [
      { label: 'Numeric Column', sample: 'balance', why: 'The column whose value evolves from the previous row.' },
      { label: 'Per Entity (Partition)', sample: 'Auto (driving parent row)', why: 'Keeps an independent trajectory for each account_id.' },
      { label: 'Memory / Smoothness (φ)', sample: '0.90 (or 1.00 for Random Walk)', why: 'Higher values keep each step close to the previous step.' },
      { label: 'Drift per Step / Noise', sample: '+$50/step, noise ±$120', why: 'Controls average trend and typical random step size.' },
      { label: 'Starting Formula (opt)', sample: "#parent['opening_balance']", why: 'Seeds month 1 directly from the parent account.' },
    ],
    result: 'Each account starts at its opening_balance and drifts smoothly month-to-month, reflecting cleanly off min/max bounds.',
  },
  'cat-deps': {
    id: 'cat-deps',
    title: 'Conditional Categories (CPT)',
    shortBadge: 'Category Rules',
    color: 'grape',
    summary:
      'Choose weighted category values based on 1+ other columns (including parent.col or fk.col.attr), with pipe-joined keys and a * fallback.',
    exampleTitle: 'Scenario: Region & Plan → Billing Cycle',
    scenario:
      'Enterprise customers almost always pay annually, especially in the US, while solo and team accounts mostly pay monthly.',
    tables: [
      { name: 'organizations', cols: 'org_id, country, plan_tier', role: 'Parent table' },
      { name: 'subscriptions', cols: 'sub_id, org_id, billing_cycle', role: 'Child table (add rule here)' },
    ],
    problem:
      'A single flat CODE_SET gives SOLO and ENTERPRISE the exact same billing-cycle split, skewing revenue analytics.',
    fields: [
      { label: 'Given Columns', sample: 'parent.country, parent.plan_tier', why: 'Input columns joined with | to look up the row.' },
      { label: 'Target Column', sample: 'billing_cycle', why: 'Output column populated from the matching weighted list.' },
      { label: 'Case Rows', sample: 'US|ENTERPRISE → ANNUAL:90, MONTHLY:10', why: 'Add a * → MONTHLY:80, ANNUAL:20 row as a catch-all fallback.' },
    ],
    result: 'US Enterprise subscriptions are ~90% annual, while unmatched combinations cleanly use the * fallback weights.',
  },
};

export const INVARIANT_TYPE_LABELS: Record<BusinessInvariantType, { label: string; color: string }> = {
  PARENT_CHILD_CARDINALITY: { label: 'Child Row Count', color: 'indigo' },
  LIFECYCLE_ORDER: { label: 'Step-by-Step History', color: 'teal' },
  STATE_MACHINE: { label: 'Workflow Branches', color: 'lime' },
  SIBLING_SUM: { label: 'Exact Total', color: 'violet' },
  SCOPED_FK: { label: 'Same Owner / Tenant', color: 'grape' },
  NON_OVERLAPPING_RANGE: { label: 'No Double-Booking', color: 'yellow' },
  EXCLUSIVE_GROUP: { label: 'Either / Or', color: 'orange' },
  LOGICAL_UNIQUE: { label: 'No Duplicates', color: 'cyan' },
  ROW_PREDICATE: { label: 'Row Check', color: 'pink' },
};

interface RuleExamplePopoverProps {
  ruleId: RuleGuideId;
  size?: 'xs' | 'sm';
}

/**
 * Clean blue (i) info icon button that opens a scenario-rich, 1-to-1 field-mapped
 * worked example Popover on click without adding any clutter to forms or cards.
 */
export function RuleExamplePopover({ ruleId, size = 'xs' }: RuleExamplePopoverProps) {
  const [opened, setOpened] = useState(false);
  const guide = BUSINESS_RULE_GUIDES[ruleId];

  return (
    <Popover
      opened={opened}
      onChange={setOpened}
      width={560}
      position="bottom-start"
      withArrow
      shadow="lg"
      withinPortal
      zIndex={400}
    >
      <Popover.Target>
        <Tooltip label="See scenario & field-by-field example" disabled={opened} withArrow>
          <ActionIcon
            component="span"
            role="button"
            tabIndex={0}
            size={size}
            radius="xl"
            variant={opened ? 'filled' : 'light'}
            color="blue"
            aria-label={`See example for ${guide.title}`}
            onClick={(e) => {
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
        style={{ maxWidth: '94vw', overflow: 'hidden' }}
      >
        {/* Header: Scenario title & explanation */}
        <Box
          px="sm"
          py="xs"
          style={{
            borderBottom: '1px solid var(--mantine-color-default-border)',
            background: 'var(--mantine-color-blue-light)',
          }}
        >
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap="xs">
            <div>
              <Group gap={6} mb={2}>
                <Badge size="xs" color={guide.color} variant="filled">
                  {guide.shortBadge}
                </Badge>
                <Text size="xs" fw={700}>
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

        {/* Tables involved + Problem solved */}
        <Stack gap={6} px="sm" py="xs" style={{ borderBottom: '1px solid var(--mantine-color-default-border)' }}>
          <Text size="10px" fw={700} tt="uppercase" c="dimmed">
            Tables in this scenario
          </Text>
          <Stack gap={3}>
            {guide.tables.map((t, i) => (
              <Group key={i} gap={6} wrap="wrap" align="baseline">
                <Code fz="11px" fw={700} c="blue">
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
              background: 'var(--mantine-color-yellow-light)',
            }}
          >
            <Text size="11px">
              <strong>Problem without this rule:</strong> {guide.problem}
            </Text>
          </Box>
        </Stack>

        {/* 1-to-1 Field mapping table */}
        <Box style={{ maxHeight: 230, overflowY: 'auto' }}>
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
                  <Table.Td ff="monospace" c="blue">
                    {f.sample}
                  </Table.Td>
                  <Table.Td c="dimmed">{f.why}</Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </Box>

        {/* Concrete generated result */}
        <Box
          px="sm"
          py={7}
          style={{
            borderTop: '1px solid var(--mantine-color-default-border)',
            background: 'var(--mantine-color-teal-light)',
          }}
        >
          <Text size="11px">
            <strong>What SDG generates:</strong> {guide.result}
          </Text>
        </Box>
      </Popover.Dropdown>
    </Popover>
  );
}
