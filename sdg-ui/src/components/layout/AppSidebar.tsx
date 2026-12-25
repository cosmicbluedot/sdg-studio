import { AppShell, Box, NavLink, Stack, Text, Tooltip } from '@mantine/core';
import { Database, FileCode2, GitBranch, Play, Settings, ShieldAlert, ShieldCheck, Zap } from 'lucide-react';
import type { MouseEvent } from 'react';
import { formatSqlTableName, formatTableId, type ProjectConfig, type TableDef } from '../../types';
import type { NavSection } from '../../utils/routing';

interface AppSidebarProps {
  section: NavSection;
  tables?: TableDef[];
  config: ProjectConfig | null;
  resizingSidebar: boolean;
  onStartSidebarResize: (e: MouseEvent) => void;
  onNavigate: (section: NavSection) => void;
  onOpenCopyMaskPolicy?: () => void;
  onOpenYaml: () => void;
  onOpenSettings: () => void;
  onCloseMobileNav?: () => void;
}

const PII_COLUMN_HINT_RE =
  /(^|_)(email|e_mail|ssn|social_security|phone|mobile|dob|birth_?date|date_of_birth|credit_?card|card_?num|card_?number|passport|iban|tax_?id|national_?id)($|_)/i;

function hasUnmaskedPiiColumns(tables: TableDef[], config: ProjectConfig | null): boolean {
  if (tables.length === 0) return false;
  const maskingTables = config?.masking?.tables ?? {};
  for (const t of tables) {
    const fq = formatTableId(t.id);
    const sqlName = formatSqlTableName(t.id);
    const maskedCols = maskingTables[fq] ?? maskingTables[sqlName] ?? maskingTables[t.id.name] ?? {};
    const maskedKeys = new Set(Object.keys(maskedCols).map((k) => k.toLowerCase()));
    for (const col of t.columns) {
      if (PII_COLUMN_HINT_RE.test(col.name) && !maskedKeys.has(col.name.toLowerCase())) {
        return true;
      }
    }
  }
  return false;
}

export function AppSidebar({
  section,
  tables = [],
  config,
  resizingSidebar,
  onStartSidebarResize,
  onNavigate,
  onOpenCopyMaskPolicy,
  onOpenYaml,
  onOpenSettings,
  onCloseMobileNav,
}: AppSidebarProps) {
  const unmaskedPii = hasUnmaskedPiiColumns(tables, config);

  const go = (sec: NavSection) => {
    onNavigate(sec);
    onCloseMobileNav?.();
  };

  const goYaml = () => {
    onOpenYaml();
    onCloseMobileNav?.();
  };

  const goSettings = () => {
    onOpenSettings();
    onCloseMobileNav?.();
  };

  const isSchemaActive = section === 'sources' || section === 'rules';
  const isGraphActive = section === 'diagram';
  const isRulesActive = section === 'business-rules' || section === 'templates';
  const isGenerateActive = section === 'runs';
  const isCopyMaskActive = section === 'copy-mask';
  const isVendingActive = section === 'vending';
  const isIntegrateActive = section === 'yaml';
  const isSettingsActive = section === 'settings';

  return (
    <AppShell.Navbar p="xs">
      <hr
        aria-orientation="vertical"
        aria-label="Resize sidebar"
        className={`sdg-sidebar-resizer${resizingSidebar ? ' sdg-sidebar-resizer--active' : ''}`}
        title="Drag to resize sidebar"
        onMouseDown={onStartSidebarResize}
      />
      <Stack gap="md" h="100%" py={4}>
        {/* Zone 1: MODEL */}
        <Stack gap={2}>
          <Text className="sdg-sidebar-section-label">MODEL</Text>
          <NavLink
            className="sdg-nav-item"
            data-testid="nav-sources"
            active={isSchemaActive}
            aria-current={isSchemaActive ? 'page' : undefined}
            label="Schema"
            leftSection={<Database size={15} aria-hidden="true" />}
            onClick={() => go('sources')}
          />
          <NavLink
            className="sdg-nav-item"
            data-testid="nav-diagram"
            active={isGraphActive}
            aria-current={isGraphActive ? 'page' : undefined}
            label="Graph"
            leftSection={<GitBranch size={15} aria-hidden="true" />}
            onClick={() => go('diagram')}
          />
          <NavLink
            className="sdg-nav-item"
            data-testid="nav-business-rules"
            active={isRulesActive}
            aria-current={isRulesActive ? 'page' : undefined}
            label="Rules & Gates"
            leftSection={<ShieldCheck size={15} aria-hidden="true" />}
            onClick={() => go('business-rules')}
          />
        </Stack>

        {/* Zone 2: DELIVER */}
        <Stack gap={2}>
          <Text className="sdg-sidebar-section-label">DELIVER</Text>
          <NavLink
            className="sdg-nav-item"
            data-testid="nav-runs"
            active={isGenerateActive}
            aria-current={isGenerateActive ? 'page' : undefined}
            label="Generate"
            leftSection={<Play size={15} aria-hidden="true" />}
            onClick={() => go('runs')}
          />
          <NavLink
            className="sdg-nav-item"
            data-testid="nav-copy-mask"
            active={isCopyMaskActive}
            aria-current={isCopyMaskActive ? 'page' : undefined}
            label="Copy & Mask"
            leftSection={<ShieldAlert size={15} aria-hidden="true" />}
            rightSection={
              unmaskedPii ? (
                <Tooltip label="Unmasked PII columns detected — click to open PII Policy" withArrow>
                  <Box
                    component="span"
                    role="img"
                    className="sdg-pii-dot"
                    aria-label="Unmasked PII columns detected"
                    data-testid="copy-mask-pii-dot"
                    style={{ cursor: 'pointer' }}
                    onClick={(e) => {
                      if (!onOpenCopyMaskPolicy) return;
                      e.stopPropagation();
                      onOpenCopyMaskPolicy();
                      onCloseMobileNav?.();
                    }}
                  />
                </Tooltip>
              ) : null
            }
            onClick={() => go('copy-mask')}
          />
          <NavLink
            className="sdg-nav-item"
            data-testid="nav-vending"
            active={isVendingActive}
            aria-current={isVendingActive ? 'page' : undefined}
            label="Vending"
            leftSection={<Zap size={15} aria-hidden="true" />}
            onClick={() => go('vending')}
          />
        </Stack>

        {/* Zone 3: PLATFORM */}
        <Stack gap={2}>
          <Text className="sdg-sidebar-section-label">PLATFORM</Text>
          <NavLink
            className="sdg-nav-item"
            data-testid="nav-yaml"
            active={isIntegrateActive}
            aria-current={isIntegrateActive ? 'page' : undefined}
            label="Integrate"
            leftSection={<FileCode2 size={15} aria-hidden="true" />}
            onClick={goYaml}
          />
          <NavLink
            className="sdg-nav-item"
            data-testid="nav-settings"
            active={isSettingsActive}
            aria-current={isSettingsActive ? 'page' : undefined}
            label="Settings"
            leftSection={<Settings size={15} aria-hidden="true" />}
            onClick={goSettings}
          />
        </Stack>
      </Stack>
    </AppShell.Navbar>
  );
}
