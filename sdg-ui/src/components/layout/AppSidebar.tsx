import type { MouseEvent } from 'react';
import { AppShell, Badge, Group, NavLink, Paper, Stack, Text } from '@mantine/core';
import {
  Database,
  FileCode2,
  GitBranch,
  Play,
  Settings,
  ShieldAlert,
  ShieldCheck,
  SlidersHorizontal,
  Table2,
} from 'lucide-react';
import type { ProjectConfig, TableDef } from '../../types';
import { countProjectBusinessRules } from '../../utils/projectHelpers';
import type { NavSection } from '../../utils/routing';

interface AppSidebarProps {
  section: NavSection;
  tableCount: number;
  activeTableDef: TableDef | null;
  config: ProjectConfig | null;
  projectRunCount: number;
  resizingSidebar: boolean;
  onStartSidebarResize: (e: MouseEvent) => void;
  onNavigate: (section: NavSection) => void;
  onOpenYaml: () => void;
  onOpenSettings: () => void;
}

export function AppSidebar({
  section,
  tableCount,
  activeTableDef,
  config,
  projectRunCount,
  resizingSidebar,
  onStartSidebarResize,
  onNavigate,
  onOpenYaml,
  onOpenSettings,
}: AppSidebarProps) {
  const businessRuleCount = countProjectBusinessRules(config);
  const templateAndGateCount =
    Object.keys(config?.templates ?? {}).length + (config?.assertions?.length ?? 0) + (config?.invariants?.length ?? 0);
  const maskedPiiCount = Object.values(config?.masking?.tables ?? {}).reduce(
    (s, c) => s + Object.keys(c ?? {}).length,
    0
  );

  return (
    <AppShell.Navbar p="sm">
      <hr
        aria-orientation="vertical"
        aria-label="Resize sidebar"
        className={`sdg-sidebar-resizer${resizingSidebar ? ' sdg-sidebar-resizer--active' : ''}`}
        title="Drag to resize sidebar"
        onMouseDown={onStartSidebarResize}
      />
      <Stack gap="sm" h="100%" justify="space-between">
        <Stack gap={4}>
          <Text size="11px" fw={600} c="dimmed" tt="uppercase" px={8} pt={2} pb={2} style={{ letterSpacing: '0.04em' }}>
            Project
          </Text>
          <NavLink
            active={section === 'sources' || section === 'rules'}
            label="Schema"
            leftSection={<Database size={15} />}
            rightSection={
              <Badge size="xs" variant="light" color="gray">
                {tableCount}
              </Badge>
            }
            onClick={() => onNavigate('sources')}
          />
          {section === 'rules' && activeTableDef && (
            <Paper
              ml={14}
              px={8}
              py={5}
              radius="sm"
              withBorder
              style={{
                borderLeft: '2px solid var(--mantine-color-indigo-6)',
                background: 'var(--sdg-surface-subtle)',
              }}
            >
              <Group gap={6} wrap="nowrap">
                <Table2 size={12} color="var(--mantine-color-indigo-6)" style={{ flexShrink: 0 }} />
                <Text size="xs" fw={500} truncate>
                  {activeTableDef.id.name}
                </Text>
              </Group>
            </Paper>
          )}
          <NavLink
            active={section === 'diagram'}
            label="Graph"
            leftSection={<GitBranch size={15} />}
            onClick={() => onNavigate('diagram')}
          />
          <NavLink
            active={section === 'business-rules'}
            label="Rules"
            leftSection={<ShieldCheck size={15} />}
            rightSection={
              businessRuleCount > 0 ? (
                <Badge size="xs" variant="light" color="gray">
                  {businessRuleCount}
                </Badge>
              ) : null
            }
            onClick={() => onNavigate('business-rules')}
          />
          <NavLink
            active={section === 'templates'}
            label="Templates"
            leftSection={<SlidersHorizontal size={15} />}
            rightSection={
              templateAndGateCount > 0 ? (
                <Badge size="xs" variant="light" color="gray">
                  {templateAndGateCount}
                </Badge>
              ) : null
            }
            onClick={() => onNavigate('templates')}
          />
          <NavLink
            active={section === 'yaml'}
            label="Integrate"
            leftSection={<FileCode2 size={15} />}
            onClick={onOpenYaml}
          />
          <NavLink
            active={section === 'runs'}
            label="Runs"
            leftSection={<Play size={15} />}
            rightSection={
              projectRunCount > 0 ? (
                <Badge size="xs" color="gray" variant="light">
                  {projectRunCount}
                </Badge>
              ) : null
            }
            onClick={() => onNavigate('runs')}
          />
          <NavLink
            active={section === 'copy-mask'}
            label="Migrate"
            leftSection={<ShieldAlert size={15} />}
            rightSection={
              maskedPiiCount > 0 ? (
                <Badge size="xs" color="orange" variant="light">
                  {maskedPiiCount} PII
                </Badge>
              ) : null
            }
            onClick={() => onNavigate('copy-mask')}
          />
          <NavLink
            active={section === 'settings'}
            label="Settings"
            leftSection={<Settings size={15} />}
            onClick={onOpenSettings}
          />
        </Stack>
      </Stack>
    </AppShell.Navbar>
  );
}
