import {
  ActionIcon,
  AppShell,
  Avatar,
  Badge,
  Burger,
  Button,
  Divider,
  Group,
  Kbd,
  Menu,
  Paper,
  Select,
  Text,
  Title,
  Tooltip,
  UnstyledButton,
  VisuallyHidden,
} from '@mantine/core';
import {
  ChevronDown,
  Database,
  Eye,
  History,
  KeyRound,
  LogOut,
  Moon,
  Plus,
  Search,
  ShieldCheck,
  Sun,
  User,
  UserCheck,
} from 'lucide-react';
import type { AuthMeResponse, WorkspaceSummary } from '../../types';
import { roleBadgeColor } from '../../utils/projectHelpers';
import type { NavSection } from '../../utils/routing';
import { BrandMark } from '../ui/BrandMark';

interface AppHeaderProps {
  appBrandName: string;
  colorScheme: string;
  onToggleColorScheme: () => void;
  mobileNavOpened?: boolean;
  onToggleMobileNav?: () => void;
  workspaces: WorkspaceSummary[];
  activeWs: string | null;
  activeSummary: WorkspaceSummary | null;
  projectSelectData: { group: string; items: { value: string; label: string }[] }[];
  isMultiDs: boolean;
  dataSourceCount: number;
  projectVersion: number | null;
  storageEngine: string;
  tableCount: number;
  section: NavSection;
  authMe: AuthMeResponse | null;
  openAuthMode: boolean;
  activeUserRole: string;
  canCreateProjects: boolean;
  onGoHome: () => void;
  onSwitchProject: (name: string) => void;
  onOpenVersionHistory: () => void;
  onOpenCommandPalette: () => void;
  onOpenLivePreview?: () => void;
  livePreviewTooltip?: string;
  onOpenNewProject: () => void;
  onSwitchDevPersona: (email: string) => void;
  onOpenAdminPortal: () => void;
  onOpenAccessControl: () => void;
  onLogout: () => void;
}

export function AppHeader({
  appBrandName,
  colorScheme,
  onToggleColorScheme,
  mobileNavOpened = false,
  onToggleMobileNav,
  workspaces,
  activeWs,
  activeSummary,
  projectSelectData,
  isMultiDs,
  dataSourceCount,
  projectVersion,
  storageEngine,
  tableCount,
  section,
  authMe,
  openAuthMode,
  activeUserRole,
  canCreateProjects,
  onGoHome,
  onSwitchProject,
  onOpenVersionHistory,
  onOpenCommandPalette,
  onOpenLivePreview,
  livePreviewTooltip,
  onOpenNewProject,
  onSwitchDevPersona,
  onOpenAdminPortal,
  onOpenAccessControl,
  onLogout,
}: AppHeaderProps) {
  const hasAuthUser = Boolean(authMe && authMe.authMode !== 'none' && authMe.user);
  const showProjectMenu = Boolean(activeWs || canCreateProjects);

  return (
    <AppShell.Header>
      <div className="sdg-header-grid">
        {/* Anchor 1: Brand + Project Switcher + Project Context Menu */}
        <Group gap="xs" wrap="nowrap" style={{ minWidth: 0 }}>
          {onToggleMobileNav && (
            <Burger
              opened={mobileNavOpened}
              onClick={onToggleMobileNav}
              hiddenFrom="md"
              size="xs"
              aria-label="Toggle navigation"
            />
          )}
          <Tooltip label={`Go to ${appBrandName} Home`} withArrow>
            <UnstyledButton
              onClick={onGoHome}
              aria-label={`Go to ${appBrandName} Home`}
              style={{ borderRadius: 6, padding: '2px 4px', cursor: 'pointer', flexShrink: 0 }}
            >
              <Group gap={7} wrap="nowrap">
                <BrandMark size={24} />
                <Title order={5} style={{ whiteSpace: 'nowrap', fontSize: 14.5 }}>
                  {appBrandName}
                </Title>
              </Group>
            </UnstyledButton>
          </Tooltip>

          <Divider orientation="vertical" my="sm" visibleFrom="xs" />

          <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
            <Select
              size="xs"
              w={{ base: 148, sm: 210, lg: 238 }}
              comboboxProps={{ width: 320, position: 'bottom-start' }}
              placeholder="Choose project"
              aria-label="Active project"
              data={projectSelectData}
              value={activeWs}
              renderOption={({ option }) => {
                const ws = workspaces.find((w) => w.name === option.value);
                const roleLabel = authMe?.user?.appAdmin ? 'APP_ADMIN' : ws?.myRole;
                return (
                  <Group justify="space-between" wrap="nowrap" gap="xs" w="100%">
                    <Text size="xs" truncate>
                      {option.label}
                    </Text>
                    {!openAuthMode && roleLabel && (
                      <Badge size="xs" variant="light" color={roleBadgeColor(roleLabel)} style={{ flexShrink: 0 }}>
                        {roleLabel}
                      </Badge>
                    )}
                  </Group>
                );
              }}
              onChange={(v) => {
                if (v && v !== activeWs) onSwitchProject(v);
              }}
            />

            {showProjectMenu && (
              <Menu position="bottom-start" shadow="md" width={248}>
                <Menu.Target>
                  <Button
                    size="xs"
                    variant="subtle"
                    color="gray"
                    px={8}
                    rightSection={<ChevronDown size={12} opacity={0.65} aria-hidden="true" />}
                    style={{ flexShrink: 0 }}
                  >
                    <Group gap={5} wrap="nowrap">
                      <Text size="xs" fw={500} ff={projectVersion != null ? 'monospace' : undefined}>
                        {projectVersion != null ? `v${projectVersion}` : 'Project'}
                      </Text>
                      {isMultiDs && (
                        <Badge size="xs" variant="light" color="gray" visibleFrom="lg">
                          {dataSourceCount} DBs
                        </Badge>
                      )}
                      <VisuallyHidden> Project options</VisuallyHidden>
                    </Group>
                  </Button>
                </Menu.Target>
                <Menu.Dropdown>
                  {activeWs && (
                    <>
                      <Paper px="sm" py={6} style={{ background: 'transparent' }}>
                        <Group justify="space-between" gap="xs" wrap="nowrap">
                          <Text size="xs" fw={600} truncate>
                            {activeWs}
                          </Text>
                          {activeSummary?.sample && (
                            <Badge size="xs" variant="light" color="gray">
                              Sample
                            </Badge>
                          )}
                        </Group>
                        <Group gap={6} mt={2} wrap="wrap">
                          <Tooltip
                            label="SDG Studio metadata store engine (not your project's target DB dialect)"
                            withArrow
                          >
                            <Text size="11px" c="dimmed">
                              Meta Store: {storageEngine}
                            </Text>
                          </Tooltip>
                          {isMultiDs && (
                            <Text size="11px" c="dimmed">
                              · {dataSourceCount} DBs
                            </Text>
                          )}
                        </Group>
                      </Paper>
                      <Menu.Divider />
                    </>
                  )}
                  {activeWs && projectVersion != null && (
                    <Menu.Item
                      leftSection={<History size={14} aria-hidden="true" />}
                      rightSection={
                        <Text size="11px" ff="monospace" c="dimmed">
                          v{projectVersion}
                        </Text>
                      }
                      onClick={onOpenVersionHistory}
                    >
                      Revision History
                    </Menu.Item>
                  )}
                  {activeWs && isMultiDs && (
                    <Menu.Item leftSection={<Database size={14} aria-hidden="true" />} onClick={onGoHome}>
                      {dataSourceCount} Connected Databases
                    </Menu.Item>
                  )}
                  {canCreateProjects && (
                    <>
                      {activeWs && <Menu.Divider />}
                      <Menu.Item
                        color="indigo"
                        leftSection={<Plus size={14} aria-hidden="true" />}
                        onClick={onOpenNewProject}
                      >
                        New Project
                      </Menu.Item>
                    </>
                  )}
                </Menu.Dropdown>
              </Menu>
            )}
          </Group>
        </Group>

        {/* Anchor 2: Centered Quiet ⌘K Command Bar */}
        <div className="sdg-header-center">
          <UnstyledButton className="sdg-cmd-trigger" visibleFrom="md" onClick={onOpenCommandPalette}>
            <Group gap="xs" wrap="nowrap" style={{ minWidth: 0 }}>
              <Search size={13} opacity={0.6} style={{ flexShrink: 0 }} aria-hidden="true" />
              <Text size="xs" c="dimmed" truncate>
                Search tables, columns, rules, or actions…
              </Text>
            </Group>
            <Kbd size="xs" aria-hidden="true" style={{ flexShrink: 0 }}>
              ⌘K
            </Kbd>
          </UnstyledButton>
          <Tooltip label="Search tables, columns, rules, or actions (⌘K)" withArrow>
            <ActionIcon
              size="md"
              variant="default"
              hiddenFrom="md"
              aria-label="Search tables, columns, rules, or actions"
              onClick={onOpenCommandPalette}
            >
              <Search size={14} />
            </ActionIcon>
          </Tooltip>
        </div>

        {/* Anchors 3 & 4: Single Primary Context Action (Live Preview) + Consolidated User Avatar Menu */}
        <Group gap="xs" wrap="nowrap" justify="flex-end" style={{ flexShrink: 0 }}>
          {activeWs && tableCount > 0 && onOpenLivePreview && (
            <Tooltip
              label={livePreviewTooltip ?? 'Synthesize an instant 25-row in-memory preview of your current draft'}
            >
              <Button
                size="xs"
                variant="default"
                leftSection={<Eye size={13} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
                onClick={onOpenLivePreview}
              >
                Live Preview
              </Button>
            </Tooltip>
          )}

          <Menu position="bottom-end" shadow="md" width={296}>
            <Menu.Target>
              {hasAuthUser && authMe?.user ? (
                <Button
                  size="xs"
                  variant={section === 'admin' ? 'light' : 'subtle'}
                  color={section === 'admin' ? 'indigo' : 'gray'}
                  px={6}
                  data-testid="account-menu-trigger"
                  leftSection={
                    <Avatar size={22} radius="xl" color={roleBadgeColor(activeUserRole)} aria-hidden="true">
                      <span aria-hidden="true">
                        {(authMe.user.displayName || authMe.user.email).slice(0, 1).toUpperCase()}
                      </span>
                    </Avatar>
                  }
                  rightSection={<ChevronDown size={12} opacity={0.6} aria-hidden="true" />}
                >
                  <Text size="xs" fw={500} maw={112} truncate visibleFrom="sm">
                    {authMe.user.displayName}
                  </Text>
                  <VisuallyHidden> account menu</VisuallyHidden>
                </Button>
              ) : (
                <ActionIcon
                  size="md"
                  variant="subtle"
                  color="gray"
                  data-testid="account-menu-trigger"
                  aria-label="Account and appearance menu"
                >
                  <User size={15} />
                </ActionIcon>
              )}
            </Menu.Target>
            <Menu.Dropdown>
              {hasAuthUser && authMe?.user && (
                <>
                  <Paper px="sm" py={8} style={{ background: 'transparent' }}>
                    <Group justify="space-between" wrap="nowrap" gap="xs">
                      <Text size="xs" fw={700} truncate>
                        {authMe.user.displayName}
                      </Text>
                      <Badge size="xs" variant="light" color={roleBadgeColor(activeUserRole)} style={{ flexShrink: 0 }}>
                        {activeUserRole}
                      </Badge>
                    </Group>
                    <Text size="11px" c="dimmed" truncate>
                      {authMe.user.email} · {authMe.authMode === 'dev' ? 'DEV ROLE MODE' : authMe.providerName}
                    </Text>
                  </Paper>
                  <Menu.Divider />
                </>
              )}

              <Menu.Label>Appearance</Menu.Label>
              <Menu.Item
                leftSection={colorScheme === 'dark' ? <Sun size={14} /> : <Moon size={14} />}
                rightSection={
                  <Text size="11px" c="dimmed">
                    {colorScheme === 'dark' ? 'Dark' : 'Light'}
                  </Text>
                }
                onClick={onToggleColorScheme}
              >
                Toggle theme
              </Menu.Item>

              {hasAuthUser && authMe?.authMode === 'dev' && authMe.devPersonas.length > 0 && (
                <>
                  <Menu.Divider />
                  <Menu.Label>Switch Dev Persona</Menu.Label>
                  {authMe.devPersonas.map((p) => {
                    const isActive = p.email.toLowerCase() === authMe.user?.email.toLowerCase();
                    return (
                      <Menu.Item
                        key={p.id}
                        leftSection={<UserCheck size={14} opacity={isActive ? 1 : 0.45} />}
                        rightSection={
                          <Badge size="xs" variant={isActive ? 'filled' : 'light'} color={roleBadgeColor(p.roleBadge)}>
                            {p.roleBadge}
                          </Badge>
                        }
                        onClick={() => onSwitchDevPersona(p.email)}
                      >
                        <Text size="xs" fw={isActive ? 700 : 500}>
                          {p.displayName}
                        </Text>
                        <Text size="10px" c="dimmed" lineClamp={1}>
                          {p.email}
                        </Text>
                      </Menu.Item>
                    );
                  })}
                </>
              )}

              {hasAuthUser && authMe?.user && (authMe.user.canAccessAdminPortal || authMe.user.canManageApiTokens) && (
                <>
                  <Menu.Divider />
                  {authMe.user.canAccessAdminPortal && (
                    <Menu.Item leftSection={<ShieldCheck size={14} />} onClick={onOpenAdminPortal}>
                      {authMe.user.appAdmin ? 'Platform Admin Portal' : 'Project Admin Portal'}
                    </Menu.Item>
                  )}
                  {authMe.user.canManageApiTokens && (
                    <Menu.Item leftSection={<KeyRound size={14} />} onClick={onOpenAccessControl}>
                      CI/CD API Tokens
                    </Menu.Item>
                  )}
                </>
              )}

              {hasAuthUser && authMe?.authMode === 'oidc' && (
                <>
                  <Menu.Divider />
                  <Menu.Item color="red" leftSection={<LogOut size={14} />} onClick={onLogout}>
                    Sign Out
                  </Menu.Item>
                </>
              )}
            </Menu.Dropdown>
          </Menu>
        </Group>
      </div>
    </AppShell.Header>
  );
}
