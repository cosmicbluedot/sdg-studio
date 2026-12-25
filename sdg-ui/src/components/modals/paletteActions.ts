import type { NavSection } from '../../utils/routing';
import type { RulesAndGatesTab } from '../RulesAndGatesView';
import type { PaletteAction } from './CommandPaletteModal';

export interface PaletteActionHandlers {
  onNavigate: (
    sec: NavSection,
    opts?: { table?: string | null; focusColumn?: string | null; rulesTab?: RulesAndGatesTab; pushHistory?: boolean }
  ) => void;
  onOpenYamlTab: (tab: 'yaml' | 'history') => void;
  onOpenSettingsTab: (tab: 'general' | 'drivers') => void;
  onOpenAccess: () => void;
  onOpenScope: () => void;
  onOpenSmart: () => void;
  onOpenProfiler: () => void;
  onOpenPii: () => void;
  onOpenLivePreview: () => void;
  onOpenViewSynthesis: () => void;
  onOpenNewWs: () => void;
  onToggleColorScheme: () => void;
}

export function buildWorkspacePaletteActions(h: PaletteActionHandlers): PaletteAction[] {
  return [
    { label: 'Schema (Sources & Tables)', group: 'View', run: () => h.onNavigate('sources') },
    { label: 'Graph (ER Map)', group: 'View', run: () => h.onNavigate('diagram') },
    {
      label: 'Rules & Gates (Cross-Table Rules)',
      group: 'View',
      run: () => h.onNavigate('business-rules', { rulesTab: 'rules' }),
    },
    {
      label: 'Column Templates',
      group: 'View',
      keywords: 'templates reusable patterns wildcards',
      run: () => h.onNavigate('business-rules', { rulesTab: 'templates' }),
    },
    {
      label: 'Quality Gates & Assertions',
      group: 'View',
      keywords: 'templates quality gates invariants ci assertions',
      run: () => h.onNavigate('business-rules', { rulesTab: 'gates' }),
    },
    { label: 'Generate (Synthetic Runs & History)', group: 'View', run: () => h.onNavigate('runs') },
    { label: 'Copy & Mask (PII Migration)', group: 'View', run: () => h.onNavigate('copy-mask') },
    { label: 'Vending (Test Data Vending API & Pools)', group: 'View', run: () => h.onNavigate('vending') },
    { label: 'Integrate (YAML, History, CI/CD, Webhooks)', group: 'View', run: () => h.onOpenYamlTab('yaml') },
    { label: 'Settings (Defaults, Drivers & Access)', group: 'View', run: () => h.onOpenSettingsTab('general') },
    { label: 'Auto-Configure Smart Rules', group: 'Action', run: h.onOpenSmart },
    { label: 'Zero-PII Profile (DB / CSV / profile.json)', group: 'Action', run: h.onOpenProfiler },
    { label: 'Auto-PII Scan & Bind Rules', group: 'Action', run: h.onOpenPii },
    { label: 'From SQL View (Synthesize Rules)', group: 'Action', run: h.onOpenViewSynthesis },
    { label: 'Live Preview (25 rows)', group: 'Action', run: h.onOpenLivePreview },
    { label: 'New Project', group: 'Action', keywords: 'create workspace', run: h.onOpenNewWs },
    {
      label: 'Toggle Theme (Light / Dark)',
      group: 'Action',
      keywords: 'appearance mode',
      run: h.onToggleColorScheme,
    },
    { label: 'Version History & Restore', group: 'Action', run: () => h.onOpenYamlTab('history') },
    { label: 'JDBC Drivers Manager', group: 'Action', run: () => h.onOpenSettingsTab('drivers') },
    { label: 'Access Control & API Tokens', group: 'Action', run: h.onOpenAccess },
    { label: 'Manage Project Table Scope', group: 'Action', run: h.onOpenScope },
  ];
}
