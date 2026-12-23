import {
  ActionIcon,
  AppShell,
  Avatar,
  Badge,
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
} from '@mantine/core';
import {
  ChevronDown,
  Eye,
  FolderKanban,
  History,
  KeyRound,
  LogOut,
  Moon,
  Plus,
  Search,
  ShieldCheck,
  Sparkles,
  Sun,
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
  canEditActive: boolean;
  canCreateProjects: boolean;
  onGoHome: () => void;
  onSwitchProject: (name: string) => void;
  onOpenVersionHistory: () => void;
  onOpenCommandPalette: () => void;
  onOpenLivePreview?: () => void;
  livePreviewTooltip?: string;
  onOpenSmartRules: () => void;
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
  canEditActive,
  canCreateProjects,
  onGoHome,
  onSwitchProject,
  onOpenVersionHistory,
  onOpenCommandPalette,
  onOpenLivePreview,
  livePreviewTooltip,
  onOpenSmartRules,
  onOpenNewProject,
  onSwitchDevPersona,
  onOpenAdminPortal,
  onOpenAccessControl,
  onLogout,
}: AppHeaderProps) {
  return (
    <AppShell.Header>
      <Group h="100%" px="md" justify="space-between" wrap="nowrap" gap="sm" style={{ overflow: 'hidden' }}>
        <Group gap="sm" wrap="nowrap" style={{ flex: '1 1 auto', minWidth: 0 }}>
          <Tooltip label={`Go to ${appBrandName} Home`} withArrow>
            <UnstyledButton
              onClick={onGoHome}
              aria-label={`Go to ${appBrandName} Home`}
              style={{ borderRadius: 6, padding: '2px 4px', cursor: 'pointer', flexShrink: 0 }}
            >
              <Group gap="xs" wrap="nowrap">
                <BrandMark size={28} />
                <Title order={4} style={{ whiteSpace: 'nowrap' }}>
                  {appBrandName}
                </Title>
              </Group>
            </UnstyledButton>
          </Tooltip>

          <Divider orientation="vertical" my="sm" />

          <Group gap="xs" wrap="nowrap" style={{ flex: '1 1 auto', minWidth: 0 }}>
            <FolderKanban size={15} opacity={0.65} style={{ flexShrink: 0 }} />
            <Select
              size="xs"
              style={{ flex: '0 1 235px', minWidth: 140 }}
              comboboxProps={{ width: 330, position: 'bottom-start' }}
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
            {activeSummary?.sample && (
              <Badge size="xs" color="gray" variant="light" visibleFrom="xl" style={{ flexShrink: 0 }}>
                Sample
              </Badge>
            )}
            {isMultiDs && (
              <Badge size="xs" color="gray" variant="default" visibleFrom="xl" style={{ flexShrink: 0 }}>
                {dataSourceCount} DBs
              </Badge>
            )}
            {activeWs && projectVersion != null && (
              <Tooltip label={`Open version history (${storageEngine})`}>
                <Badge
                  size="xs"
                  color="gray"
                  variant="default"
                  visibleFrom="xl"
                  style={{ cursor: 'pointer', flexShrink: 0 }}
                  leftSection={<History size={10} />}
                  onClick={onOpenVersionHistory}
                >
                  v{projectVersion}
                </Badge>
              </Tooltip>
            )}
          </Group>
        </Group>

        <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
          <Button
            size="xs"
            variant="default"
            w={{ lg: 215, xl: 245 }}
            visibleFrom="lg"
            justify="space-between"
            leftSection={<Search size={13} opacity={0.65} />}
            rightSection={<Kbd size="xs">⌘K</Kbd>}
            styles={{ label: { flex: 1, textAlign: 'left', fontWeight: 400, color: 'var(--mantine-color-dimmed)' } }}
            onClick={onOpenCommandPalette}
          >
            Search or jump...
          </Button>
          <Tooltip label="Jump to table or page (⌘K)" withArrow>
            <ActionIcon
              size="md"
              variant="default"
              hiddenFrom="lg"
              aria-label="Jump to table or page"
              onClick={onOpenCommandPalette}
            >
              <Search size={14} />
            </ActionIcon>
          </Tooltip>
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
          {activeWs && canEditActive && tableCount > 0 && (
            <Tooltip label="Analyze tables, constraints & relationships to auto-suggest realistic rules">
              <Button
                size="xs"
                variant="default"
                leftSection={<Sparkles size={13} color="var(--mantine-color-indigo-6)" />}
                onClick={onOpenSmartRules}
              >
                Auto-Configure
              </Button>
            </Tooltip>
          )}
          {canCreateProjects && (
            <Button
              size="xs"
              variant="filled"
              color="indigo"
              leftSection={<Plus size={14} />}
              onClick={onOpenNewProject}
            >
              New Project
            </Button>
          )}
          {authMe && authMe.authMode !== 'none' && authMe.user && (
            <Menu position="bottom-end" shadow="md" width={300}>
              <Menu.Target>
                <Button
                  size="xs"
                  variant={section === 'admin' ? 'light' : 'default'}
                  color={section === 'admin' ? 'indigo' : undefined}
                  px={8}
                  leftSection={
                    <Avatar size={18} radius="xl" color={roleBadgeColor(activeUserRole)}>
                      {(authMe.user.displayName || authMe.user.email).slice(0, 1).toUpperCase()}
                    </Avatar>
                  }
                  rightSection={<ChevronDown size={12} opacity={0.6} />}
                >
                  <Text size="xs" fw={500} maw={120} truncate>
                    {authMe.user.displayName}
                  </Text>
                </Button>
              </Menu.Target>
              <Menu.Dropdown>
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
                {authMe.authMode === 'dev' && authMe.devPersonas.length > 0 && (
                  <>
                    <Menu.Label>Switch Dev Persona (Matches Keycloak Realm)</Menu.Label>
                    {authMe.devPersonas.map((p) => {
                      const isActive = p.email.toLowerCase() === authMe.user?.email.toLowerCase();
                      return (
                        <Menu.Item
                          key={p.id}
                          leftSection={<UserCheck size={14} opacity={isActive ? 1 : 0.45} />}
                          rightSection={
                            <Badge
                              size="xs"
                              variant={isActive ? 'filled' : 'light'}
                              color={roleBadgeColor(p.roleBadge)}
                            >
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
                    <Menu.Divider />
                  </>
                )}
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
                {authMe.authMode === 'oidc' && (
                  <>
                    <Menu.Divider />
                    <Menu.Item color="red" leftSection={<LogOut size={14} />} onClick={onLogout}>
                      Sign Out
                    </Menu.Item>
                  </>
                )}
              </Menu.Dropdown>
            </Menu>
          )}
          <Divider orientation="vertical" my="xs" />
          <ActionIcon variant="default" onClick={onToggleColorScheme} aria-label="Toggle theme">
            {colorScheme === 'dark' ? <Sun size={16} /> : <Moon size={16} />}
          </ActionIcon>
        </Group>
      </Group>
    </AppShell.Header>
  );
}
