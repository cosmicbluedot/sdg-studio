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
  | 'hierarchy'
  | 'distribution-shapes'
  | 'fit-samples'
  | 'what-if'
  | 'count-curve'
  | 'student-t-tails'
  | 'zero-pii-profiler'
  | 'differential-privacy'
  | 'auto-pii'
  | 'schema-drift'
  | 'smart-subset'
  | 'fpe-masking'
  | 'date-lag-curve'
  | 'date-seasonality'
  | 'parent-skew'
  | 'statistical-fidelity'
  | 'bulk-loader'
  | 'data-vending'
  | 'vending-pools';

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
  problemLabel?: string;
  tablesLabel?: string;
  fields: RuleFieldGuide[];
  result: string;
  resultLabel?: string;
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
      { label: 'Count Curve & Average (opt)', sample: 'Spiky (Neg. Bin.) · avg 4 · r = 0.8', why: 'Flat gives equal odds; Poisson clusters around avg; Neg. Bin. creates realistic heavy-user spikes.' },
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
      { label: 'Day-Gap Shape (opt)', sample: 'Log-Normal · median 7d, P90 45d', why: 'Most transitions happen quickly while a realistic tail takes weeks (instead of flat uniform gaps).' },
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
      { label: 'Day-Gap Shape (opt)', sample: 'Exponential · median 3d', why: 'Makes most status transitions resolve quickly with occasional long-tail delays.' },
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
      { label: 'Extreme Tail Behavior (opt)', sample: 'Student-t df = 3 (Heavy Crash Tails)', why: 'Makes rare extreme highs/lows happen together (e.g., market crashes or simultaneous spikes).' },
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
  'distribution-shapes': {
    id: 'distribution-shapes',
    title: 'Value Shape (Statistical Curve)',
    shortBadge: 'Curve Shape',
    color: 'indigo',
    summary:
      'Pick a real-world probability curve instead of flat uniform randomness so test values cluster where real production data lives.',
    exampleTitle: 'Scenario: Matching Real Columns to the Right Curve',
    scenario:
      'An e-commerce app has four numeric columns — customer ratings, order totals, daily support tickets, and enterprise spend — each with a very different natural shape.',
    tables: [
      { name: 'orders', cols: 'total_amount (most $40–$80, few $2,000)', role: 'Use Log-Normal (right-skewed money)' },
      { name: 'reviews', cols: 'rating_score (0–100, clustered near 90)', role: 'Use Beta α=6, β=1.2 (left-skewed)' },
      { name: 'accounts', cols: 'ticket_count (0, 1, 2… steady)', role: 'Use Poisson (or Neg. Bin. for bursty)' },
    ],
    problem:
      'A flat Uniform(0, 2000) order amount averages $1,000 with just as many $1,950 orders as $50 orders — completely unlike real customers.',
    fields: [
      { label: 'Flat (Uniform)', sample: 'Min 1, Max 10', why: 'Every number has equal odds (good for random IDs or roll dice).' },
      { label: 'Bell Curve (Normal)', sample: 'Typical 700, P10 620, P90 780', why: 'Symmetric scores clustered around a typical middle (credit scores, heights); Mean/Std Dev available under Advanced.' },
      { label: 'Skewed Money (Log-Normal)', sample: 'Typical 65, P90 220', why: 'Positive amounts with many typical values and a long high tail (prices, salaries).' },
      { label: 'Bounded / Left-Skewed (Beta)', sample: '0–100, α=5, β=1.5', why: 'Percentages, uptime, or ratings that hug the top (α > β), bottom (β > α), or both ends (U-shaped).' },
      { label: '80/20 Power Law (Pareto)', sample: 'Min 10, α=1.16', why: 'Extreme winner-take-all data (most tiny, top ~20% hold ~80% of volume at α = 1.16).' },
      { label: 'Poisson / Neg. Binomial', sample: 'Avg 3 (Neg. Bin. r=0.8)', why: 'Whole-number counts; pick Neg. Bin. when a few entities have huge bursts.' },
      { label: 'Empirical / Exact-Zero Chance', sample: 'Percentiles · 25% zeros', why: 'Multi-peak/irregular shapes, plus an exact spike of zeros (e.g., 25% $0 discounts).' },
    ],
    result: 'Generated columns match production medians, skew, tails, and zero rates — automatically verified via KS score in the Quality Report.',
  },
  'fit-samples': {
    id: 'fit-samples',
    title: 'Fit Curve from Pasted Numbers',
    shortBadge: 'Auto-Fit',
    color: 'indigo',
    summary:
      'Paste a quick list of anonymized sample numbers and let SDG pick and fill the best-fitting curve automatically — without saving the raw numbers.',
    exampleTitle: 'Scenario: Reproducing Real Invoice Amounts Without a DB Connection',
    scenario:
      'A QA engineer has 15 sample invoice totals from a spreadsheet and wants realistic synthetic invoices without guessing α, β, or σ parameters.',
    tables: [
      { name: 'invoices', cols: 'invoice_id, subtotal_usd (DECIMAL)', role: 'Column rule drawer (edit here)' },
    ],
    problem:
      'Manually tuning distribution names and shape parameters by trial and error takes time — and storing raw prod numbers in YAML is unsafe.',
    fields: [
      { label: 'Paste sample numbers', sample: '0, 0, 42, 48, 55, 63, 78, 110, 145, 290, 540', why: 'Separate by commas, spaces, or newlines (min 3 numbers; never saved).' },
      { label: 'Integer counts (checkbox)', sample: 'Unchecked for decimals', why: 'Check for whole-number counts (e.g., retries, tickets) to prefer Poisson or Negative Binomial.' },
      { label: 'Auto-Fit Curve', sample: 'Click Auto-Fit Curve', why: 'Scores Normal, Log-Normal, Beta, Pareto, Poisson, Neg. Bin., and Empirical via KS distance.' },
    ],
    result: 'SDG fills in the winning curve (e.g., LOG_NORMAL + 18% zero rate + median/P90) and discards your pasted numbers immediately.',
    resultLabel: 'What happens:',
  },
  'what-if': {
    id: 'what-if',
    title: 'What-If / Stress Test Overlay',
    shortBadge: 'What-If',
    color: 'orange',
    summary:
      'Temporarily shift, widen, or inject extreme outliers on top of a column’s base curve to stress-test fraud rules, billing limits, or inflation — without losing your baseline.',
    exampleTitle: 'Scenario: Black Friday + Inflation Stress Test',
    scenario:
      'Your baseline orders.total_amount has median $65, and you want to test whether your fraud detector catches a +25% surge in basket size plus 2% extreme 4×–10× spikes.',
    tables: [
      { name: 'orders', cols: 'order_id, total_amount (base: LOG_NORMAL, med $65)', role: 'Column rule drawer (toggle overlay)' },
    ],
    problem:
      'Editing Min/Max/Median directly destroys your carefully profiled baseline curve when you want to switch back after testing.',
    fields: [
      { label: 'Apply What-If shock', sample: 'ON', why: 'Turn OFF anytime to instantly revert to the untouched base curve.' },
      { label: 'Shift Median (%)', sample: '+25%', why: 'Shifts every generated value upward (+25%) or downward (-20%).' },
      { label: 'Spread / Volatility (×)', sample: '1.5×', why: 'Stretches (> 1) or tightens (< 1) volatility around the typical value.' },
      { label: 'Outlier Chance / Min / Max', sample: '2% · 4× to 10×', why: 'Randomly multiplies 2% of rows by 4×–10× (clamped cleanly to Min/Max).' },
    ],
    result: 'Orders shift up ~25% with wider spread and ~2% extreme spikes while your baseline Log-Normal settings remain intact.',
  },
  'count-curve': {
    id: 'count-curve',
    title: 'Child Row Count Curve',
    shortBadge: 'Count Curve',
    color: 'indigo',
    summary:
      'Control how child row counts are spread across parents — flat, Poisson (steady average), or Negative Binomial (many small parents plus a few huge whales).',
    exampleTitle: 'Scenario: Customers & Orders (Few Power Buyers)',
    scenario:
      'Most customers place 1–3 orders per year, while a small handful of corporate buyers place 20–50 orders — creating realistic database hot-spots.',
    tables: [
      { name: 'customers', cols: 'customer_id, email', role: 'Parent table' },
      { name: 'orders', cols: 'order_id, customer_id → customers', role: 'Child table (configure row count here)' },
    ],
    problem:
      'A flat "0–50 rows per parent" gives almost every customer ~25 orders, missing both single-order shoppers and skewed pagination/index bugs.',
    fields: [
      { label: 'Min – Max rows per parent', sample: '0 to 50', why: 'Hard lower and upper guardrails per parent row.' },
      { label: 'Count curve', sample: 'Spiky (Neg. Bin.)', why: 'Flat = uniform; Poisson = tight cluster around avg; Neg. Bin. = spiky long tail.' },
      { label: 'Average (avg)', sample: '3.5', why: 'Target mean number of child rows per parent.' },
      { label: 'Dispersion (r)', sample: '0.8 (Neg. Bin. only)', why: 'Smaller r (e.g. 0.5–1.5) = much spikier; larger r (10+) looks like Poisson.' },
    ],
    result: 'Most customers get 0–4 orders, the average stays near 3.5, and a realistic few get 20–50 orders.',
  },
  'student-t-tails': {
    id: 'student-t-tails',
    title: 'Extreme Tail Behavior (Student-t)',
    shortBadge: 'Crash Tails',
    color: 'indigo',
    summary:
      'Switch a Linked Columns group from a standard Gaussian copula to a Student-t copula so extreme highs and extreme crashes happen together more often.',
    exampleTitle: 'Scenario: Market Stress & Correlated Portfolio Losses',
    scenario:
      'Two linked columns — daily_return_a and daily_return_b — move together moderately (r = 0.65) on normal days, but during a crash both plummet at the exact same time.',
    tables: [
      { name: 'risk_snapshots', cols: 'snap_id, daily_return_a, daily_return_b', role: 'Linked Columns rule (edit here)' },
    ],
    problem:
      'A standard Gaussian copula makes simultaneous extreme 1-in-100 events almost impossible, under-testing risk engines, alerts, and circuit breakers.',
    fields: [
      { label: 'Gaussian (Standard)', sample: 'Default', why: 'Smooth correlation with calm, independent extreme tails.' },
      { label: 'Moderate Crisis (df = 6)', sample: 'df = 6', why: 'Noticeably more joint highs/lows than Gaussian while keeping daily data typical.' },
      { label: 'Heavy / Extreme (df = 2.5–3)', sample: 'df = 3', why: 'Strong joint tail dependence — extreme spikes and crashes hit both columns together.' },
    ],
    result: 'Normal-day correlation stays at r = 0.65, while joint extreme-tail events increase realistically and are reported in Statistical Fidelity.',
  },
  'zero-pii-profiler': {
    id: 'zero-pii-profiler',
    title: 'Zero-PII Statistical Profiler',
    shortBadge: 'Zero-PII',
    color: 'teal',
    summary:
      'Learn real curves, weighted categories, correlations, blank-together groups, parent-child count curves, CPTs, and PII columns from a CSV, live read-only DB, or air-gapped profile.json — without storing raw rows.',
    exampleTitle: 'Scenario: Profiling Production Orders Safely Across an Air-Gap',
    scenario:
      'Your security team blocks SDG Studio from reaching the production DB, so a DBA runs sdg-cli profile inside prod to export a tiny aggregate profile.json (no customer emails, SSNs, or rows) and imports it into Studio.',
    tables: [
      { name: 'orders (prod CSV / DB)', cols: 'amount, tax, status, email, ssn, country, currency', role: 'Read-only input (never persisted)' },
      { name: 'orders-profile.json', cols: 'quantiles, r=0.92, k-filtered counts, PII flags', role: 'Portable zero-PII summary artifact' },
    ],
    tablesLabel: 'Inputs & output in this scenario',
    problem:
      'Copying raw production CSVs into dev or guessing rules by hand either leaks PII or misses skew, zero-inflation, correlations, and whale customers.',
    problemLabel: 'Problem without this:',
    fields: [
      { label: 'Upload CSV(s)', sample: 'orders.csv (auto-matches table)', why: 'Streamed row-by-row in memory only; never written to disk.' },
      { label: 'Live Database', sample: 'Read-only replica JDBC URL', why: 'Runs bounded scans + pure-aggregate parent-child count SQL; passwords never saved.' },
      { label: 'Import profile.json', sample: 'Upload or paste CLI output', why: 'Copy the shown sdg-cli command, run inside prod, then inspect & apply the JSON here.' },
      { label: 'Privacy Guardrails', sample: 'DP ε = 2.0 · k ≥ 5 · Suppress PII ON', why: 'Adds Laplace noise, hides rare values below k, and strips histograms from detected PII.' },
      { label: 'What to Apply & Overwrite', sample: 'Check curves/PII · Overwrite OFF', why: 'Applies straight to your unsaved draft without replacing custom rules you already wrote.' },
    ],
    result: 'Your draft gets realistic curves, correlations, null groups, CPTs, and safe Faker rules for PII — while zero raw rows, emails, SSNs, or rare tags appear in profile.json.',
    resultLabel: 'What happens:',
  },
  'differential-privacy': {
    id: 'differential-privacy',
    title: 'Differential Privacy (ε) & k-Anonymity',
    shortBadge: 'Privacy',
    color: 'teal',
    summary:
      'Protects individuals and rare edge cases inside profile.json using Laplace noise (ε), minimum bucket counts (k-anonymity), tail outlier trimming, and automatic PII histogram suppression.',
    exampleTitle: 'Scenario: Hiding a Rare VIP Tier & One $999M Outlier',
    scenario:
      'An orders table has 10,000 rows, including 2 rows with status = "VIP_EXEC_SECRET", 1 row with amount = $999,999,999, and an email column containing real addresses.',
    tables: [
      { name: 'orders', cols: 'status (2 rare rows), amount (1 huge outlier), email (PII)', role: 'Source data being summarized' },
    ],
    problem:
      'Even aggregate SQL like GROUP BY or MAX(amount) can leak a single person’s rare tag, exact extreme salary, or low-cardinality email list.',
    problemLabel: 'Problem without this:',
    fields: [
      { label: 'Enable Differential Privacy (ε)', sample: 'ON · ε = 2.0', why: 'Lower ε (0.5–1.0) = stronger privacy & more noise; 2.0 is a balanced default; 5–10 = very light noise.' },
      { label: 'k-anonymity min', sample: '5', why: 'Any category appearing fewer than 5 times (like the 2 VIP rows) is rolled into __OTHER__ or dropped.' },
      { label: 'Max rows / table', sample: '5,000', why: 'Caps reservoir sample size so billion-row tables profile quickly in bounded RAM.' },
      { label: 'Suppress PII histograms', sample: 'ON', why: 'Detects PII by name + content (email, SSN, Luhn card, IBAN) and omits raw value buckets entirely.' },
    ],
    result: 'VIP_EXEC_SECRET and all emails are completely absent from profile.json, the $999M outlier is winsorized away from released quantiles, and quantiles stay strictly increasing (PAVA).',
    resultLabel: 'What happens:',
  },
  'auto-pii': {
    id: 'auto-pii',
    title: 'Auto-PII Classification & Rule Binding',
    shortBadge: 'Auto-PII',
    color: 'orange',
    summary:
      'Scans schema columns for sensitive/PII data (and flags category, sensitivity tier, and confidence), then binds safe synthetic Faker/Pattern rules and/or Copy & Mask policies in one click.',
    exampleTitle: 'Scenario: Securing a Newly Imported Customers Table',
    scenario:
      'You upload DDL for customers containing email, ssn, iban, card_num, city, and notes. You want realistic fake data in synthetic runs AND masking rules ready for Copy & Mask.',
    tables: [
      { name: 'customers', cols: 'email, ssn, iban, card_num, city, notes', role: 'Scanned schema table' },
    ],
    problem:
      'Manually configuring Faker providers and Copy & Mask rules across dozens of tables is slow and easy to miss on columns like tax_id or routing_num.',
    problemLabel: 'Problem without this:',
    fields: [
      { label: 'Sensitivity Filter', sample: 'High / Medium pre-checked', why: 'HIGH (SSN, PAN, IBAN, secrets) & MEDIUM (email, phone, DOB) start checked; LOW (city, notes) is opt-in.' },
      { label: 'Confidence & Source', sample: '95% · Name (or Name + Content)', why: 'Shows why a column matched; run Zero-PII Profiler for content-based SSN/Luhn/IBAN detection on vague column names.' },
      { label: 'Apply synthetic Faker/Pattern rules', sample: 'ON', why: 'Sets safe Faker/Pattern rules (e.g., ssn → id.testSsn, iban → finance.validIban, card → finance.luhnCard).' },
      { label: 'Also add to Copy & Mask policy', sample: 'ON', why: 'Also populates masking.tables so live Copy & Mask migrations protect the same columns.' },
      { label: 'Overwrite existing rules', sample: 'OFF', why: 'Keeps any custom column rule you already tuned unless you opt in to replace it.' },
    ],
    result: 'Updates your unsaved project draft immediately — review in the editor and click Save to persist.',
    resultLabel: 'What happens:',
  },
  'schema-drift': {
    id: 'schema-drift',
    title: 'Schema Drift & Auto-Heal Draft',
    shortBadge: 'Schema Drift',
    color: 'red',
    summary:
      'Compares your updated DDL or live DB schema against the previous snapshot — flagging column and constraint changes, listing every broken project rule, and offering 1-click draft cleanup.',
    exampleTitle: 'Scenario: Backend Migration Drops a Column & Tightens NOT NULL',
    scenario:
      'Your app team drops orders.legacy_col, changes price from DECIMAL to VARCHAR, makes note NOT NULL, and removes fk_orders_org.',
    tables: [
      { name: 'orders (before → after)', cols: 'legacy_col (removed), price (DECIMAL→VARCHAR), note (NOT NULL)', role: 'Drifted table' },
    ],
    problem:
      'Stale rules referencing dropped columns, non-zero nullRate on NOT NULL columns, or mismatched RANGE types fail generation until hunted down one by one.',
    problemLabel: 'Problem without this:',
    fields: [
      { label: 'Column & Constraint Badges', sample: 'REMOVED, TYPE_CHANGED, PK_CHANGED, FK_REMOVED', why: 'Red/orange badges highlight breaking changes; blue/gray badges are safe additions.' },
      { label: 'Impacted Project Rules', sample: 'orders.note: nullRate 30% on NOT NULL', why: 'Pinpoints every column rule, linked group, null group, CPT, XOR, invariant, or logical FK affected.' },
      { label: 'Auto-Heal Draft Rules', sample: 'Click button (optional)', why: 'Removes orphaned table/column rules, resets nullRate to 0, drops incompatible RANGE rules, and prunes dangling refs.' },
    ],
    result: 'Only your unsaved draft is updated (preserved rules on untouched columns stay intact); review the bulleted action log and click Save when ready.',
    resultLabel: 'What happens:',
  },
  'smart-subset': {
    id: 'smart-subset',
    title: 'Smart Relational Subsetting (Anchor Slice)',
    shortBadge: 'Smart Subset',
    color: 'teal',
    summary:
      'Extract a small, 100% referentially-intact slice of a database starting from one anchor table — pulling children downward and required parents upward until fixpoint, without exploding into the whole DB.',
    exampleTitle: 'Scenario: Copy Only 2026 Orders (Without Pulling 2024 Orders)',
    scenario:
      'Production has 1M orders across 2024–2026. You want a tiny QA database containing ONLY 2026 orders, their line items, the customers who placed them, the products they bought, and all currencies — skipping noisy audit logs.',
    tables: [
      { name: 'orders', cols: 'id (PK), customer_id → customers, order_year', role: 'Anchor table (start here)' },
      { name: 'order_items / audit_logs', cols: 'order_id → orders, product_id → products', role: 'Children (pull order_items DOWN, skip audit_logs)' },
      { name: 'customers / products / countries', cols: 'PKs referenced by selected rows', role: 'Parents (pull ONLY referenced rows UP)' },
      { name: 'currencies', cols: 'code (PK)', role: 'Full-copy lookup table' },
    ],
    problem:
      'Naive subsetting either leaves orphan FKs (missing customers/products) or walks back DOWN from products into every 2024 order that bought the same item — accidentally copying the whole database!',
    problemLabel: 'Problem without this:',
    fields: [
      { label: 'Anchor Table', sample: 'public.orders (PK: id)', why: 'Starting table (must have a PRIMARY KEY; composite PKs are supported).' },
      { label: 'Sampling Mode & Amount', sample: 'WHERE Only (or 5% / 500 rows)', why: 'Uses deterministic reservoir sampling seeded by your mask seed across all 7 SQL dialects.' },
      { label: 'Optional Anchor SQL WHERE Filter', sample: "order_year = 2026 AND tenant_id = 'ACME'", why: 'Sanitized read-only filter applied to the anchor before sampling.' },
      { label: 'Full-Copy Reference Tables', sample: 'public.currencies', why: 'Copied 100% so dropdowns/lookup tables keep every code.' },
      { label: 'Exclude Tables from Downward Walk', sample: 'public.audit_logs', why: 'Skipped during downward child walk (warns if a required NOT NULL FK needs it).' },
      { label: 'Downward / Upward / Self-Ref', sample: 'ON · ON · ON', why: 'Downward gets children; Upward closes parent FKs (never reverses back down!); Self-Ref orders managers before reports.' },
      { label: 'Depth / Children / Safety Cap', sample: 'opt: depth 3 · 50/parent · cap 100k', why: 'Prevents a single whale account with 100k events from bloating your QA slice.' },
      { label: 'Preview Plan / Estimate Live', sample: 'Offline graph · Live read-only counts', why: 'Check traversal roles offline, or fetch exact row-count reduction (zero raw rows/PKs returned).' },
    ],
    result: 'Copies only 2026 orders, their order_items, the exact matching customers/products/countries, and all currencies — zero orphan FKs, zero 2024 orders pulled back in.',
    resultLabel: 'What happens:',
  },
  'fpe-masking': {
    id: 'fpe-masking',
    title: 'Format-Preserving Encryption (FPE)',
    shortBadge: 'FPE · Bijective',
    color: 'teal',
    summary:
      'Deterministically scramble values while keeping their exact length, character classes (digits/upper/lower), delimiters, and optional check digits — with ZERO collisions (1-to-1 bijection) and exact reversibility under the same key & tweak.',
    exampleTitle: 'Scenario: Masking Linked PK/FK IDs & Payment Cards',
    scenario:
      'You need to copy customers and orders to QA while masking customer_id (PK → FK), acct_code (UNIQUE, must start with CUST-), card_num (must keep 6-digit BIN & pass Luhn), and iban (must keep country code & pass mod-97).',
    tables: [
      { name: 'customers', cols: 'id (PK), acct_code (UNIQUE), card_num, iban', role: 'Parent table (mask here)' },
      { name: 'orders', cols: 'order_id, customer_id → customers(id)', role: 'Child table (use SAME tweak on customer_id!)' },
    ],
    problem:
      'Random/hash masking can collide on UNIQUE or PK columns, breaks VARCHAR lengths or Luhn/IBAN validators, and cannot be reversed when debugging a ticket with an authorized key.',
    problemLabel: 'Problem without this:',
    fields: [
      { label: 'FPE · Format & Case', sample: 'CUST-0048 → CUST-7912', why: 'Preserves digits, UPPER, lower, and hyphens/spaces (0 collisions).' },
      { label: 'FPE · Card (BIN + Luhn)', sample: '4111-11**-****-***C', why: 'Keeps 6-digit BIN by default, preserves dashes, and recomputes a valid Luhn check digit.' },
      { label: 'FPE · SSN / FPE · IBAN', sample: '123-45-6789 · DE89 …', why: 'Keeps SSN dashes; IBAN keeps country code + spaces and recomputes mod-97 check digits.' },
      { label: 'FPE · Integer ID', sample: '1042 → 7831 (4 digits)', why: 'Preserves sign & digit count (or Min–Max); INT/BIGINT/DECIMAL match identically across tables.' },
      { label: 'Shared Tweak / Domain (gear)', sample: 'cust_id (on BOTH tables)', why: 'Columns sharing a tweak map identically so joins & FKs stay intact; different tweaks isolate unrelated columns.' },
      { label: 'Keep Prefix / Keep Suffix', sample: 'Prefix 4 · Suffix 0', why: 'Leaves leading/trailing active characters unchanged (e.g., keep CUST in CUST-0048).' },
      { label: 'Test FPE (Sandbox)', sample: 'Click Test FPE', why: 'Runs strictly in memory and shows Original → Masked → Decrypted + Luhn/IBAN/collision badges.' },
    ],
    result: 'customers.id = 1042 and orders.customer_id = 1042 both become 7831 (FK stays valid, 0 collisions), every card passes Luhn, and secrets are never saved to YAML.',
    resultLabel: 'What happens:',
  },
  'date-lag-curve': {
    id: 'date-lag-curve',
    title: 'Date Gap Curve (Lag Shape)',
    shortBadge: 'Gap Curve',
    color: 'teal',
    summary:
      'Control whether follow-up dates (like shipped_at or paid_at) happen right away with an occasional slow outlier, cluster around a typical SLA, or spread evenly.',
    exampleTitle: 'Scenario: Order-to-Shipment Delay',
    scenario:
      'Most orders ship within 1–3 days of order_date, while a few backordered items take up to 30 days — instead of an unrealistic flat average of 15 days.',
    tables: [
      { name: 'orders', cols: 'order_date, shipped_date (1–30 days after)', role: 'Relative-date column (or lifecycle/workflow step)' },
    ],
    problem:
      'A flat 1–30 day lag makes a 29-day delay just as common as next-day shipping, triggering false SLA-breach alerts in every test run.',
    fields: [
      { label: 'Min / Max Days After', sample: '1 to 30', why: 'Hard lower and upper day bounds from the base date.' },
      { label: 'Gap Curve', sample: 'Log-Normal (or Exponential)', why: 'Exponential peaks at Min and tapers; Log-Normal peaks near Median with a long tail; Normal is symmetric.' },
      { label: 'Median Days (opt)', sample: '2', why: 'Half of generated rows fall on or before this lag.' },
      { label: 'P90 Days (opt)', sample: '7', why: '90% of rows finish within 7 days; the remaining 10% form the slow tail up to Max.' },
      { label: 'Business days only', sample: 'ON', why: 'Snaps any Saturday/Sunday result forward to Monday.' },
    ],
    result: 'Most shipments land 1–3 days after order_date, ~10% take 7–30 days, and none land on weekends.',
  },
  'date-seasonality': {
    id: 'date-seasonality',
    title: 'Date Distribution & Seasonality',
    shortBadge: 'Seasonality',
    color: 'teal',
    summary:
      'Shape dates and timestamps to match real traffic cycles — recency bias, weekday/hour rhythms, month-end billing surges, annual growth trends, and burst windows.',
    exampleTitle: 'Scenario: B2B Invoices with Month-End & Growth Spikes',
    scenario:
      'Your SaaS billing table spans 2024–2025: volume grows +25% YoY, spikes 2.5× at month-end, drops near zero on weekends, and jumps 5× during a promo week.',
    tables: [
      { name: 'invoices', cols: 'invoice_id, issued_at (DATE / TIMESTAMP)', role: 'Column rule drawer (edit here)' },
    ],
    problem:
      'Flat dates put just as many B2B invoices on Sunday in Jan 2024 as on month-end Friday in Dec 2025 — hiding reporting, partitioning, and peak-load issues.',
    fields: [
      { label: 'Date Distribution', sample: 'Seasonal Pattern / Trend / Spikes', why: 'Flat = even; Recent-weighted = skews toward End Date; Seasonal = full presets & weights.' },
      { label: 'Seasonal Preset', sample: 'Month-End Surge (or Q4 Retail)', why: 'One-click templates for business hours, payroll/billing, Q4 retail, weekend-heavy, or steady growth.' },
      { label: 'Yearly Trend (%) / Month-End Boost', sample: '+25% · 2.5×', why: 'Compounds volume across years and boosts the last few days of each month.' },
      { label: 'Custom Weekday & Month Weights', sample: 'Mon–Fri = 1, Sat–Sun = 0', why: 'Relative multipliers per day/month (0 skips that day or month entirely).' },
      { label: 'Spike / Anomaly Windows', sample: '2025-11-24..30 · 5×', why: 'Injects temporary traffic surges (e.g., Black Friday) or outages (0.1×).' },
    ],
    result: 'Generated timestamps reflect realistic weekday/month-end/growth/burst traffic and are scored via TVD in Statistical Fidelity.',
  },
  'parent-skew': {
    id: 'parent-skew',
    title: 'Parent Distribution (80/20 Zipf Skew)',
    shortBadge: '80/20 Skew',
    color: 'indigo',
    summary:
      'Decide whether child rows pick parent foreign keys evenly (Uniform) or concentrate heavily on a small set of popular "hot" parents (Zipf / 80–20 rule).',
    exampleTitle: 'Scenario: Popular Products & Power Customers',
    scenario:
      'You have 1,000 products and 10,000 order_items. In production, the top ~20% best-selling products account for ~80% of all line items, while niche items rarely sell.',
    tables: [
      { name: 'products', cols: 'product_id, sku', role: 'Parent table' },
      { name: 'order_items', cols: 'item_id, product_id → products', role: 'Child table (set Parent distribution here)' },
    ],
    problem:
      'Uniform parent selection gives every product ~10 line items — missing hot-key cache behavior, skewed SQL query plans, and long-tail pagination.',
    fields: [
      { label: 'Uniform', sample: 'Default', why: 'Every parent row gets roughly the same share of child references.' },
      { label: '80/20 Skew (Zipf)', sample: 'ZIPF', why: 'A small fraction of parents receive most child rows while most parents receive only a few (or none).' },
    ],
    result: 'Top-ranked parent rows receive the lion’s share of child rows — ideal for load testing, indexing, and realistic analytics dashboards.',
  },
  'statistical-fidelity': {
    id: 'statistical-fidelity',
    title: 'Reading Statistical Fidelity & Metrics',
    shortBadge: 'Fidelity',
    color: 'teal',
    summary:
      'Automatically checks how closely a completed run matched your configured curves, correlations, categories, seasonal dates, and business rules — separate from strict 0-violation assertions.',
    exampleTitle: 'Scenario: Reviewing a 5,000-Row Orders Run',
    scenario:
      'After generating 5,000 rows, you see 94.8% Match overall, KS-scored numeric curves, Spearman r for linked pairs, TVD for categories/dates, and one gray n=12 badge.',
    tables: [
      { name: 'Quality-Gate Assertions', cols: 'PK, FK, UNIQUE, CHECK, row rules', role: 'Strict pass/fail (must be 0 violations)' },
      { name: 'Statistical Fidelity', cols: 'curves, correlations, rules, TVD', role: 'Probabilistic realism score (0–100%)' },
    ],
    tablesLabel: 'How the two report sections differ',
    problem:
      'Even with zero broken FKs, a run could drift from your target median or correlation — or show noisy metrics simply because a table only had 12 rows.',
    problemLabel: 'Why this report exists:',
    fields: [
      { label: 'Overall Match %', sample: '≥90% teal · 75–89% yellow · <75% orange', why: 'Average fidelity across all scorable metrics (excludes low-sample and Info-only rows).' },
      { label: 'Numeric Curves (KS)', sample: 'Median 65 / 64.2 · 97.4%', why: 'Compares target vs actual curve shape (100% − max CDF gap); shows observed P10–P90.' },
      { label: 'Linked Pair (Target / Actual r)', sample: '0.65 → 0.63 · top-10% joint', why: 'Spearman rank correlation; Student-t pairs also report how often both columns hit the top 10% together.' },
      { label: 'TVD (Category / Seasonal)', sample: '0.018 (0 = identical, 1 = disjoint)', why: 'Total Variation Distance — half the sum of absolute bucket share differences; smaller is closer.' },
      { label: 'Business Rule & Info / n=…', sample: 'n=12 (gray) · Info (blue)', why: 'Tiny tables skip pass/fail to avoid false alarms; Info rows summarize deterministic rules like Exact Total.' },
    ],
    result: 'Increase row counts if you see gray n=… badges, or inspect orange rows and Diagnostics bullets to see whether a tight Min/Max or constraint clipped a curve.',
    resultLabel: 'How to act on it:',
  },
  'bulk-loader': {
    id: 'bulk-loader',
    title: 'Native Bulk Loaders & Offline Scripts',
    shortBadge: 'Bulk Load',
    color: 'teal',
    summary:
      'Streams rows straight into PostgreSQL COPY, MySQL in-memory LOAD DATA, or SQL Server SQLServerBulkCopy (zero temp files) with automatic per-table fallback to tuned JDBC batching and full surgical rollback manifests.',
    exampleTitle: 'Scenario: Loading 500,000 Rows into QA Postgres / MySQL / DB2',
    scenario:
      'You need to load customers (has IDENTITY PK) and orders (explicit PK) into PostgreSQL quickly, while still keeping 1-click surgical rollback and safe FK remapping.',
    tables: [
      { name: 'customers', cols: 'id (IDENTITY), email', role: 'Needs DB key capture when preserveSourceIds=false → JDBC fallback' },
      { name: 'orders', cols: 'order_id (PK), total', role: 'Eligible for native streaming → PG_COPY (~15–30× faster)' },
    ],
    problem:
      'Standard row-by-row INSERTs are slow on large tables, while blindly forcing native COPY breaks DB-assigned IDENTITY FK remapping or fails on unsupported MySQL/DB2 setups.',
    problemLabel: 'Problem without this:',
    fields: [
      { label: 'Load Engine: Auto', sample: 'Default (recommended)', why: 'Uses PG_COPY, MYSQL_LOAD_DATA (if opted in), or MSSQL_BULK_COPY per eligible table; falls back cleanly to tuned JDBC batch otherwise.' },
      { label: 'Load Engine: Native Only', sample: 'Strict CI benchmark', why: 'Fails fast if any table cannot use a native streaming loader instead of silently falling back.' },
      { label: 'Allow MySQL LOCAL INFILE', sample: 'OFF (opt-in)', why: 'Streams CSV strictly from memory via setLocalInfileInputStream (never reads local disk files). Leave OFF for trusted multi-row rewriteBatchedStatements.' },
      { label: 'Include native loader scripts', sample: 'Checked (with CSV)', why: 'Emits psql \\copy, MySQL LOAD DATA, bcp, Oracle sqlldr .ctl (DIRECT=TRUE), or DB2 LOAD OF DEL scripts under bulk-loaders/.' },
      { label: 'Run Loader Telemetry', sample: 'PG_COPY · 48,200 rows/s', why: 'Shows the exact engine used per table and explains any automatic fallback (e.g., local_infile=OFF or IDENTITY remapping).' },
    ],
    result: 'Eligible tables load at native bulk speed, every inserted PK is still captured in the Run Manifest for rollback, and DB2/Oracle DBAs get ready-to-run offline scripts.',
    resultLabel: 'What happens:',
  },
  'data-vending': {
    id: 'data-vending',
    title: 'Test Data Vending API (Stateless)',
    shortBadge: 'Vending API',
    color: 'indigo',
    summary:
      'Fetch a fresh, referentially intact mini-graph (parent + children, honoring every curve, copula, FPE, and business invariant) in one synchronous HTTP call — returning JSON, SQL, or CSV with zero leftover disk artifacts.',
    exampleTitle: 'Scenario: Playwright E2E Test Needs 1 Fresh Customer + Orders',
    scenario:
      'Before each checkout test, Playwright calls POST /api/v1/vend/my-shop with an API token (sdg_pat_...) and gets a brand-new valid customer, address, and order graph with a unique seed.',
    tables: [
      { name: 'customers → orders → items', cols: '1 customer + linked children', role: 'Generated in memory in parent-first FK order' },
    ],
    problem:
      'Hardcoded JSON fixtures drift out of date as schemas evolve, and shared test accounts cause flaky parallel CI runs when two tests mutate the same user.',
    problemLabel: 'Problem without this:',
    fields: [
      { label: 'Auth Header', sample: 'X-SDG-API-Key: sdg_pat_…', why: 'Reuses your existing scoped API tokens (Settings & Access), Bearer JWT, or signed-in session (requires RUN_EXECUTE).' },
      { label: 'Rows / Table', sample: '1 (capped 1–1,000)', why: 'Controls root/table size (total payload capped at 10,000 rows to keep responses fast).' },
      { label: 'Format', sample: 'JSON, SQL, or CSV', why: 'JSON returns structured tables/columns; SQL returns INSERT script; CSV returns one RFC-4180 string per table.' },
      { label: 'Seed (optional)', sample: 'Blank = auto-unique', why: 'Leave blank for a unique prime-strided seed per call, or pass a fixed seed to reproduce a bug.' },
      { label: 'Idempotency-Key (header)', sample: 'test-run-42-attempt-1', why: 'Retries within 5 minutes receive the exact same payload instead of generating a duplicate.' },
    ],
    result: 'Returns { vendId, seed, durationMs, rowCounts, tables } (or SQL/CSV) in milliseconds with qualityPassed verification.',
    resultLabel: 'What happens:',
  },
  'vending-pools': {
    id: 'vending-pools',
    title: 'Saved Scenarios & TTL-Leased Pools',
    shortBadge: 'Lease Pool',
    color: 'teal',
    summary:
      'Pre-warm named reusable test-data slices and hand them out exclusively to parallel workers (FOR UPDATE SKIP LOCKED on Postgres/MySQL, CAS/lock elsewhere) with TTL expiration, burn-after-use, and optional surgical DB rollback.',
    exampleTitle: 'Scenario: 20 Parallel CI Workers Checking Out Exclusive Customers',
    scenario:
      'Save a scenario named enterprise-customer (pool target 20, TTL 900s, burn-after-use ON). Each parallel worker calls /checkout, gets a guaranteed-unique slice, runs its test, and calls /release.',
    tables: [
      { name: 'AVAILABLE → CHECKED_OUT', cols: 'Atomic single-winner claim', role: 'Two workers can never receive the same slice' },
      { name: 'RELEASED / CONSUMED', cols: 'Re-queued or burned', role: 'Optional targetJdbc runs surgical rollback on release' },
    ],
    tablesLabel: 'Lease lifecycle',
    problem:
      'Without exclusive leases, parallel QA workers race on the same synthetic records — and generating large graphs synchronously inside every test slows CI suites down.',
    problemLabel: 'Problem without this:',
    fields: [
      { label: 'Slug & Display Name', sample: 'enterprise-customer', why: 'URL identifier used in POST /api/v1/vend/{ws}/scenarios/{slug}/checkout.' },
      { label: 'Seed Mode', sample: 'SEQUENTIAL (recommended)', why: 'Advances atomically by a large prime stride (1,000,003) so pre-warmed slices never share identical rows.' },
      { label: 'Pool Target Size & Auto-Replenish', sample: '20 · ON', why: 'Keeps 20 slices warm in the background on virtual threads; checkout still works on demand if empty.' },
      { label: 'Default TTL (seconds)', sample: '900 (15 min)', why: 'Overdue leases are automatically reaped every 30s back to AVAILABLE, CONSUMED, or EXPIRED_PENDING_ROLLBACK.' },
      { label: 'Burn after use', sample: 'ON for mutating tests', why: 'Marks released/expired slices CONSUMED so they are never handed to another test.' },
      { label: 'Optional DB targetJdbc', sample: 'Per-request only', why: 'Passwords are never saved. Pass targetJdbc on checkout to seed + record a Run Manifest, and again on release to roll back.' },
    ],
    result: 'Zero collisions across parallel workers, sub-millisecond pool checkouts, and automatic cleanup (or manifest-backed surgical rollback) when tests finish or time out.',
    resultLabel: 'What happens:',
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
  zIndex?: number;
  withinPortal?: boolean;
}

/**
 * Clean blue (i) info icon button that opens a scenario-rich, 1-to-1 field-mapped
 * worked example Popover on click without adding any clutter to forms or cards.
 */
export function RuleExamplePopover({ ruleId, size = 'xs', zIndex = 450, withinPortal = true }: RuleExamplePopoverProps) {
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
            variant={opened ? 'filled' : 'light'}
            color="blue"
            aria-label={`See example for ${guide.title}`}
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
            {guide.tablesLabel ?? 'Tables in this scenario'}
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
              <strong>{guide.problemLabel ?? 'Problem without this rule:'}</strong> {guide.problem}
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
            <strong>{guide.resultLabel ?? 'What SDG generates:'}</strong> {guide.result}
          </Text>
        </Box>
      </Popover.Dropdown>
    </Popover>
  );
}
