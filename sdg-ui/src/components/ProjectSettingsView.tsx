import { useCallback, useEffect, useState } from 'react';
import {
  ActionIcon,
  Alert,
  Autocomplete,
  Badge,
  Button,
  Card,
  Code,
  Collapse,
  Divider,
  FileButton,
  Group,
  Loader,
  Modal,
  NumberInput,
  Paper,
  ScrollArea,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Table,
  Tabs,
  Text,
  TextInput,
  Title,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  ChevronDown,
  ChevronRight,
  Copy,
  Download,
  Edit3,
  Globe,
  History,
  PlugZap,
  Plus,
  RotateCcw,
  Save,
  Settings,
  ShieldCheck,
  Trash2,
  Upload,
  Users,
} from 'lucide-react';
import { api } from '../api';
import { CanGlobal } from '../auth/AuthzContext';
import type {
  AdminUserRecord,
  AuditEvent,
  DriversResponse,
  MembershipRecord,
  ProjectConfig,
  ProjectRole,
  RoleCapabilityRow,
  TeamRecord,
} from '../types';
import { roleBadgeColor } from '../utils/projectHelpers';

const LOCALE_OPTIONS = [
  { value: 'en-US', label: 'English (US) · en-US' },
  { value: 'en-GB', label: 'English (UK) · en-GB' },
  { value: 'en-IN', label: 'English (India) · en-IN' },
  { value: 'de-DE', label: 'German (DE) · de-DE' },
  { value: 'fr-FR', label: 'French (FR) · fr-FR' },
  { value: 'es-MX', label: 'Spanish (MX) · es-MX' },
  { value: 'pt-BR', label: 'Portuguese (BR) · pt-BR' },
  { value: 'ja-JP', label: 'Japanese (JP) · ja-JP' },
];

export type SettingsViewTab = 'general' | 'access' | 'drivers' | 'audit';

interface ProjectSettingsViewProps {
  workspace: string;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit: boolean;
  myRole: string;
  canManage: boolean;
  canCreateProject: boolean;
  allowProjectDelete: boolean;
  initialTab?: SettingsViewTab;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  onRenamed: (newName: string) => Promise<void>;
  onCloned: (clonedName: string) => Promise<void>;
  onImportZip: (file: File | null) => void;
  onRequestDelete: () => void;
}

const ROLE_OPTIONS: { value: ProjectRole; label: string }[] = [
  { value: 'PROJECT_ADMIN', label: 'PROJECT_ADMIN — Full project & RBAC owner' },
  { value: 'EDITOR', label: 'EDITOR — Edit rules, schemas & PII policies' },
  { value: 'RUNNER', label: 'RUNNER — Run jobs & Copy/Mask (PII locked)' },
  { value: 'VIEWER', label: 'VIEWER — Read-only inspection' },
];

const KNOWN_GROUPS = ['sdg-project-leads', 'sdg-editors', 'sdg-qa-runners', 'sdg-auditors'];

export function ProjectSettingsView({
  workspace,
  config,
  isDirty,
  canEdit,
  myRole,
  canManage,
  canCreateProject,
  allowProjectDelete,
  initialTab = 'general',
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
  onRenamed,
  onCloned,
  onImportZip,
  onRequestDelete,
}: ProjectSettingsViewProps) {
  const [activeTab, setActiveTab] = useState<string>(initialTab);
  const [savingDefaults, setSavingDefaults] = useState(false);

  // JDBC Drivers state
  const [driversInfo, setDriversInfo] = useState<DriversResponse | null>(null);
  const [loadingDrivers, setLoadingDrivers] = useState(false);
  const [uploadingDriver, setUploadingDriver] = useState(false);

  useEffect(() => {
    setActiveTab(initialTab);
  }, [initialTab]);

  useEffect(() => {
    if (activeTab !== 'drivers' || driversInfo) return;
    setLoadingDrivers(true);
    api
      .listDrivers()
      .then(setDriversInfo)
      .catch((e) => notifications.show({ title: 'Could not load drivers', message: String(e), color: 'red' }))
      .finally(() => setLoadingDrivers(false));
  }, [activeTab, driversInfo]);

  async function handleUploadDriverJar(file: File | null) {
    if (!file) return;
    setUploadingDriver(true);
    try {
      const info = await api.uploadDriverJar(file);
      setDriversInfo(info);
      notifications.show({
        title: 'JDBC Driver Loaded',
        message: `${file.name} uploaded and registered live!`,
        color: 'teal',
      });
    } catch (e) {
      notifications.show({ title: 'Driver upload failed', message: String(e), color: 'red' });
    } finally {
      setUploadingDriver(false);
    }
  }

  const [loading, setLoading] = useState(true);
  const [memberships, setMemberships] = useState<MembershipRecord[]>([]);
  const [roleCapabilities, setRoleCapabilities] = useState<RoleCapabilityRow[]>([]);
  const [showRoleMatrix, setShowRoleMatrix] = useState(false);
  const [users, setUsers] = useState<AdminUserRecord[]>([]);
  const [teams, setTeams] = useState<TeamRecord[]>([]);
  const [auditEvents, setAuditEvents] = useState<AuditEvent[]>([]);

  // Compact Rename / Clone modals (no bulky full-width cards!)
  const [renameModalOpen, setRenameModalOpen] = useState(false);
  const [renameValue, setRenameValue] = useState(workspace);
  const [renaming, setRenaming] = useState(false);
  const [cloneModalOpen, setCloneModalOpen] = useState(false);
  const [cloneValue, setCloneValue] = useState(`${workspace}-copy`);
  const [cloning, setCloning] = useState(false);

  // Grant membership state
  const [principalType, setPrincipalType] = useState<'USER' | 'GROUP'>('USER');
  const [principalId, setPrincipalId] = useState('');
  const [grantRole, setGrantRole] = useState<ProjectRole>('EDITOR');
  const [savingMember, setSavingMember] = useState(false);

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [mRes, uRes, tRes, aRes] = await Promise.all([
        api.listMemberships(workspace),
        canManage ? api.listUsers().catch(() => []) : Promise.resolve([]),
        canManage ? api.listTeams().catch(() => []) : Promise.resolve([]),
        canManage ? api.listWorkspaceAudit(workspace, 40).catch(() => []) : Promise.resolve([]),
      ]);
      setMemberships(mRes.memberships);
      setRoleCapabilities(mRes.roleCapabilities ?? []);
      setUsers(uRes);
      setTeams(tRes);
      setAuditEvents(aRes);
    } catch (e) {
      notifications.show({ title: 'Load failed', message: String(e), color: 'red' });
    } finally {
      setLoading(false);
    }
  }, [workspace, canManage]);

  useEffect(() => {
    setRenameValue(workspace);
    setCloneValue(`${workspace}-copy`);
    void loadAll();
  }, [workspace, loadAll]);

  async function handleSaveDefaults() {
    setSavingDefaults(true);
    try {
      await onSaveConfig(config);
      notifications.show({
        title: 'Project defaults saved',
        message: `Updated generation defaults for ${workspace}.`,
        color: 'teal',
      });
    } catch (e) {
      notifications.show({ title: 'Save failed', message: String(e), color: 'red' });
    } finally {
      setSavingDefaults(false);
    }
  }

  async function handleRename() {
    if (!renameValue.trim() || renameValue.trim() === workspace) return;
    setRenaming(true);
    try {
      const res = await api.renameWorkspace(workspace, renameValue.trim());
      setRenameModalOpen(false);
      notifications.show({
        title: 'Project renamed',
        message: `"${workspace}" is now "${res.name}"`,
        color: 'teal',
      });
      await onRenamed(res.name);
    } catch (e) {
      notifications.show({ title: 'Rename failed', message: String(e), color: 'red' });
    } finally {
      setRenaming(false);
    }
  }

  async function handleClone() {
    if (!cloneValue.trim()) return;
    setCloning(true);
    try {
      const res = await api.cloneWorkspace(workspace, cloneValue.trim());
      setCloneModalOpen(false);
      notifications.show({
        title: 'Project duplicated',
        message: `Created "${res.name}" from "${workspace}"`,
        color: 'teal',
      });
      await onCloned(res.name);
    } catch (e) {
      notifications.show({ title: 'Clone failed', message: String(e), color: 'red' });
    } finally {
      setCloning(false);
    }
  }

  async function handleGrantMembership() {
    if (!principalId.trim()) return;
    setSavingMember(true);
    try {
      await api.grantMembership(workspace, {
        principalType,
        principalId: principalId.trim(),
        role: grantRole,
      });
      setPrincipalId('');
      notifications.show({
        title: 'Access updated',
        message: `Granted ${grantRole} to ${principalType} "${principalId.trim()}"`,
        color: 'teal',
      });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Grant failed', message: String(e), color: 'red' });
    } finally {
      setSavingMember(false);
    }
  }

  async function handleChangeRole(m: MembershipRecord, nextRole: ProjectRole) {
    try {
      await api.grantMembership(workspace, {
        principalType: m.principalType,
        principalId: m.principalId,
        role: nextRole,
      });
      notifications.show({
        title: 'Role updated',
        message: `${m.principalId} is now ${nextRole}`,
        color: 'teal',
      });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Role update failed', message: String(e), color: 'red' });
    }
  }

  async function handleRevoke(membershipId: string) {
    try {
      await api.revokeMembership(workspace, membershipId);
      notifications.show({ title: 'Access revoked', message: 'Removed project membership.', color: 'gray' });
      await loadAll();
    } catch (e) {
      notifications.show({ title: 'Revoke failed', message: String(e), color: 'red' });
    }
  }

  const userSuggestions = Array.from(new Set(users.map((u) => u.email)));

  return (
    <Stack gap="md">
      {/* Compact Header */}
      <Card withBorder shadow="xs" padding="md">
        <Group justify="space-between" align="center" wrap="wrap" gap="sm">
          <div>
            <Group gap="xs">
              <Title order={4}>Settings &amp; Access — {workspace}</Title>
              <Badge size="xs" variant="light" color={roleBadgeColor(myRole)}>
                {myRole}
              </Badge>
            </Group>
            <Text size="xs" c="dimmed" mt={2}>
              Configure project generation defaults, manage workspace actions, control project access, and review
              security audit events.
            </Text>
          </div>
          <Group gap="xs" wrap="wrap">
            {canManage && (
              <Button
                size="xs"
                variant="default"
                leftSection={<Edit3 size={13} />}
                onClick={() => {
                  setRenameValue(workspace);
                  setRenameModalOpen(true);
                }}
              >
                Rename
              </Button>
            )}
            {canCreateProject && (
              <Button
                size="xs"
                variant="default"
                leftSection={<Copy size={13} />}
                onClick={() => {
                  setCloneValue(`${workspace}-copy`);
                  setCloneModalOpen(true);
                }}
              >
                Duplicate
              </Button>
            )}
            <Button
              size="xs"
              variant="default"
              component="a"
              href={`/api/v1/projects/${encodeURIComponent(workspace)}/export-zip`}
              leftSection={<Download size={13} />}
            >
              Export (.zip)
            </Button>
            {canCreateProject && (
              <FileButton accept=".zip,application/zip" onChange={onImportZip}>
                {(props) => (
                  <Button {...props} size="xs" variant="default" leftSection={<Upload size={13} />}>
                    Import (.zip)
                  </Button>
                )}
              </FileButton>
            )}
          </Group>
        </Group>
      </Card>

      {/* Clean 4-Tab Settings Workspace */}
      <Card withBorder shadow="xs" padding="md">
        <Tabs value={activeTab} onChange={(v) => setActiveTab(v ?? 'general')}>
          <Tabs.List mb="md">
            <Tabs.Tab value="general" leftSection={<Settings size={14} />}>
              General &amp; Defaults
            </Tabs.Tab>
            <Tabs.Tab value="access" leftSection={<Users size={14} />}>
              Members &amp; Access ({memberships.length})
            </Tabs.Tab>
            <Tabs.Tab value="drivers" leftSection={<PlugZap size={14} />}>
              JDBC Drivers
            </Tabs.Tab>
            {canManage && (
              <Tabs.Tab value="audit" leftSection={<History size={14} />}>
                Audit Log ({auditEvents.length})
              </Tabs.Tab>
            )}
          </Tabs.List>

          {/* Tab 1: General & Generation Defaults + Danger Zone */}
          <Tabs.Panel value="general">
            <Stack gap="lg">
              <fieldset disabled={!canEdit} style={{ border: 0, padding: 0, margin: 0, minWidth: 0 }}>
                <Stack gap="sm">
                  <Group justify="space-between" wrap="wrap">
                    <div>
                      <Group gap="xs">
                        <Globe size={16} color="var(--mantine-color-indigo-6)" />
                        <Title order={5}>Project Generation Defaults &amp; Datafaker Locale</Title>
                        {isDirty && (
                          <Badge size="xs" color="orange" variant="light">
                            Unsaved changes
                          </Badge>
                        )}
                      </Group>
                      <Text size="xs" c="dimmed" mt={2}>
                        Default locale, reference date, deterministic seed, row count, and edge-case injection rate
                        applied across this project.
                      </Text>
                    </div>
                    {canEdit && (
                      <Group gap="xs">
                        <Button
                          size="xs"
                          variant="default"
                          leftSection={<RotateCcw size={13} />}
                          disabled={!isDirty}
                          onClick={onRevertConfig}
                        >
                          Revert
                        </Button>
                        <Button
                          size="xs"
                          leftSection={<Save size={13} />}
                          loading={savingDefaults}
                          disabled={!isDirty}
                          onClick={handleSaveDefaults}
                        >
                          Save Defaults
                        </Button>
                      </Group>
                    )}
                  </Group>

                  <SimpleGrid cols={{ base: 1, sm: 2, md: 3 }} spacing="sm">
                    <Select
                      size="xs"
                      label="Datafaker Locale"
                      data={LOCALE_OPTIONS}
                      value={config.locale ?? 'en-US'}
                      onChange={(v) => onConfigChange({ ...config, locale: v ?? 'en-US' })}
                    />
                    <TextInput
                      size="xs"
                      label="Reference Date (for TODAY)"
                      placeholder="Live today (or YYYY-MM-DD)"
                      value={config.referenceDate ?? ''}
                      onChange={(e) => {
                        const v = e.currentTarget.value.trim();
                        onConfigChange({ ...config, referenceDate: v || undefined });
                      }}
                    />
                    <NumberInput
                      size="xs"
                      label="Default Seed"
                      value={config.seed}
                      onChange={(v) => onConfigChange({ ...config, seed: Number(v) || 42 })}
                    />
                    <NumberInput
                      size="xs"
                      label="Default Rows / Table"
                      min={1}
                      value={config.defaultRows}
                      onChange={(v) => onConfigChange({ ...config, defaultRows: Number(v) || 100 })}
                    />
                    <NumberInput
                      size="xs"
                      label="Edge-Case Injection (%)"
                      min={0}
                      max={50}
                      suffix="%"
                      value={Math.round((config.edgeCaseRate ?? 0) * 100)}
                      onChange={(v) => onConfigChange({ ...config, edgeCaseRate: (Number(v) || 0) / 100 })}
                    />
                  </SimpleGrid>
                </Stack>
              </fieldset>

              {canManage && allowProjectDelete && (
                <>
                  <Divider />
                  <Paper withBorder p="sm" radius="md" style={{ borderColor: 'var(--mantine-color-red-4)' }}>
                    <Group justify="space-between" align="center" wrap="wrap" gap="sm">
                      <div>
                        <Text size="sm" fw={700} c="red">
                          Danger Zone
                        </Text>
                        <Text size="xs" c="dimmed">
                          Permanently delete project <strong>{workspace}</strong>, its DDL/CSV files, revision history,
                          memberships, and run artifacts.
                        </Text>
                      </div>
                      <Button
                        size="xs"
                        color="red"
                        variant="light"
                        leftSection={<Trash2 size={14} />}
                        onClick={onRequestDelete}
                      >
                        Delete Project
                      </Button>
                    </Group>
                  </Paper>
                </>
              )}
            </Stack>
          </Tabs.Panel>

          {/* Tab 2: Project Members & Access */}
          <Tabs.Panel value="access">
            <Stack gap="md">
              <Group justify="space-between" wrap="wrap">
                <Text size="xs" c="dimmed">
                  Manage individual users and OIDC/Entra/Keycloak groups with access to <strong>{workspace}</strong>.
                  Platform-wide users &amp; teams are managed in the <strong>Admin Portal</strong> (User Menu).
                </Text>
              </Group>

              {canManage && (
                <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
                  <Group align="flex-end" gap="xs" wrap="wrap">
                    <Stack gap={4}>
                      <Text size="xs" fw={500}>
                        Principal
                      </Text>
                      <SegmentedControl
                        size="xs"
                        value={principalType}
                        onChange={(v) => {
                          setPrincipalType(v as 'USER' | 'GROUP');
                          setPrincipalId('');
                        }}
                        data={[
                          { value: 'USER', label: 'User Email' },
                          { value: 'GROUP', label: 'Team / Group' },
                        ]}
                      />
                    </Stack>
                    <Autocomplete
                      size="xs"
                      label={
                        principalType === 'USER'
                          ? 'User Email (pick existing or type any email)'
                          : 'SDG Team or Entra/OIDC Group'
                      }
                      placeholder={
                        principalType === 'USER'
                          ? 'e.g. qa@sdg.local or alice@company.com'
                          : 'Pick an SDG team or type group name'
                      }
                      style={{ flex: 1, minWidth: 230 }}
                      data={
                        principalType === 'USER'
                          ? userSuggestions
                          : Array.from(new Set([...teams.map((t) => t.teamName), ...KNOWN_GROUPS]))
                      }
                      value={principalId}
                      onChange={setPrincipalId}
                    />
                    <Select
                      size="xs"
                      label="Project Role"
                      w={260}
                      data={ROLE_OPTIONS}
                      value={grantRole}
                      onChange={(v) => setGrantRole((v as ProjectRole) ?? 'EDITOR')}
                    />
                    <Button
                      size="xs"
                      leftSection={<Plus size={13} />}
                      loading={savingMember}
                      disabled={!principalId.trim()}
                      onClick={handleGrantMembership}
                    >
                      Grant Access
                    </Button>
                  </Group>
                </Paper>
              )}

              {loading ? (
                <Group justify="center" py="md">
                  <Loader size="sm" />
                </Group>
              ) : memberships.length === 0 ? (
                <Alert color="gray" variant="light">
                  <Text size="xs">
                    No explicit user or group memberships yet. Only Platform Admins (<Code fz="11px">APP_ADMIN</Code>)
                    can see this project until you grant access above.
                  </Text>
                </Alert>
              ) : (
                <Table fz="xs" highlightOnHover withTableBorder>
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th w={90}>Type</Table.Th>
                      <Table.Th>Principal</Table.Th>
                      <Table.Th w={220}>Role</Table.Th>
                      <Table.Th>Granted By</Table.Th>
                      {canManage && <Table.Th w={60} />}
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {memberships.map((m) => (
                      <Table.Tr key={m.membershipId}>
                        <Table.Td>
                          <Badge size="xs" variant="outline" color={m.principalType === 'GROUP' ? 'gray' : 'gray'}>
                            {m.principalType}
                          </Badge>
                        </Table.Td>
                        <Table.Td ff="monospace" fw={600}>
                          {m.principalId}
                        </Table.Td>
                        <Table.Td>
                          {canManage ? (
                            <Select
                              size="xs"
                              data={['PROJECT_ADMIN', 'EDITOR', 'RUNNER', 'VIEWER']}
                              value={m.role}
                              onChange={(v) => v && handleChangeRole(m, v as ProjectRole)}
                            />
                          ) : (
                            <Badge size="xs" variant="light" color={roleBadgeColor(m.role)}>
                              {m.role}
                            </Badge>
                          )}
                        </Table.Td>
                        <Table.Td c="dimmed">{m.grantedBy || 'system'}</Table.Td>
                        {canManage && (
                          <Table.Td ta="right">
                            <Tooltip label="Remove access">
                              <ActionIcon
                                className="sdg-danger-hover"
                                size="sm"
                                variant="subtle"
                                color="gray"
                                onClick={() => handleRevoke(m.membershipId)}
                              >
                                <Trash2 size={14} />
                              </ActionIcon>
                            </Tooltip>
                          </Table.Td>
                        )}
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </Table>
              )}

              {/* Collapsible Role Permissions Reference */}
              {roleCapabilities.length > 0 && (
                <div>
                  <Button
                    size="compact-xs"
                    variant="subtle"
                    color="gray"
                    leftSection={showRoleMatrix ? <ChevronDown size={13} /> : <ChevronRight size={13} />}
                    rightSection={<ShieldCheck size={12} />}
                    onClick={() => setShowRoleMatrix((v) => !v)}
                  >
                    {showRoleMatrix ? 'Hide Role Permissions Reference' : 'View Role Permissions Reference'}
                  </Button>
                  <Collapse in={showRoleMatrix}>
                    <Table fz="xs" withTableBorder mt="xs">
                      <Table.Thead>
                        <Table.Tr>
                          <Table.Th w={140}>Role</Table.Th>
                          <Table.Th>What This Role Can &amp; Cannot Do</Table.Th>
                        </Table.Tr>
                      </Table.Thead>
                      <Table.Tbody>
                        {roleCapabilities.map((rc) => (
                          <Table.Tr key={rc.role}>
                            <Table.Td>
                              <Badge size="xs" variant="light" color={roleBadgeColor(rc.role)}>
                                {rc.role}
                              </Badge>
                            </Table.Td>
                            <Table.Td>{rc.description}</Table.Td>
                          </Table.Tr>
                        ))}
                      </Table.Tbody>
                    </Table>
                  </Collapse>
                </div>
              )}
            </Stack>
          </Tabs.Panel>

          {/* Tab 3: JDBC Drivers Manager */}
          <Tabs.Panel value="drivers">
            <Stack gap="md">
              <Group justify="space-between" align="flex-start" wrap="wrap" gap="sm">
                <div style={{ flex: 1, minWidth: 240 }}>
                  <Title order={5}>JDBC Drivers Manager</Title>
                  <Text size="xs" c="dimmed" mt={2}>
                    PostgreSQL and MySQL drivers are bundled out-of-the-box. Upload proprietary enterprise JDBC driver
                    JARs (e.g. DB2 <code>db2jcc4.jar</code>, SQL Server <code>mssql-jdbc.jar</code>, Oracle{' '}
                    <code>ojdbc11.jar</code>) to hot-register them without restarting SDG.
                  </Text>
                </div>
                <CanGlobal
                  do="DRIVER_UPLOAD"
                  fallback={
                    <Text size="xs" c="dimmed">
                      Uploading server-wide JDBC drivers requires <code>DRIVER_UPLOAD</code>.
                    </Text>
                  }
                >
                  <FileButton accept=".jar" onChange={handleUploadDriverJar}>
                    {(props) => (
                      <Button
                        {...props}
                        size="xs"
                        variant="light"
                        loading={uploadingDriver}
                        leftSection={<Upload size={14} />}
                      >
                        Upload JDBC Driver (.jar)
                      </Button>
                    )}
                  </FileButton>
                </CanGlobal>
              </Group>

              {loadingDrivers ? (
                <Group justify="center" py="lg">
                  <Loader size="sm" />
                </Group>
              ) : driversInfo ? (
                <Stack gap="xs">
                  {driversInfo.dialects.map((d) => (
                    <Group
                      key={d.dialect}
                      justify="space-between"
                      px="sm"
                      py={8}
                      style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}
                    >
                      <div>
                        <Group gap="xs">
                          <Text size="sm" fw={600}>
                            {d.displayName}
                          </Text>
                          <Badge
                            size="xs"
                            color={d.available ? 'teal' : 'gray'}
                            variant={d.available ? 'filled' : 'light'}
                          >
                            {d.available ? 'Loaded' : 'Not installed'}
                          </Badge>
                          {d.bulkLoaderCapability && (
                            <Badge size="xs" color="indigo" variant="light">
                              {d.bulkLoaderCapability}
                            </Badge>
                          )}
                        </Group>
                        <Text size="xs" c="dimmed" ff="monospace">
                          {d.available ? d.driverClass : d.sampleJarHint}
                        </Text>
                      </div>
                    </Group>
                  ))}

                  {driversInfo.uploadedJars.length > 0 && (
                    <Group gap={6} wrap="wrap" mt={4}>
                      <Text size="xs" fw={600} c="dimmed">
                        Uploaded JARs:
                      </Text>
                      {driversInfo.uploadedJars.map((j) => (
                        <Badge key={j} size="xs" variant="outline" color="indigo">
                          {j}
                        </Badge>
                      ))}
                    </Group>
                  )}
                </Stack>
              ) : null}
            </Stack>
          </Tabs.Panel>

          {/* Tab 4: Security & Governance Audit Log */}
          {canManage && (
            <Tabs.Panel value="audit">
              <Stack gap="sm">
                <Text size="xs" c="dimmed">
                  Governance &amp; security audit trail for <strong>{workspace}</strong> (access changes, masking runs,
                  schema updates, and denied attempts). For YAML snapshot diffs and rollbacks, see{' '}
                  <strong>YAML &amp; CI/CD → Version History</strong>.
                </Text>
                {auditEvents.length === 0 ? (
                  <Text size="xs" c="dimmed" py="md" ta="center">
                    No audit events recorded for {workspace} yet.
                  </Text>
                ) : (
                  <ScrollArea mah={420} offsetScrollbars>
                    <Table fz="xs" withTableBorder highlightOnHover>
                      <Table.Thead>
                        <Table.Tr>
                          <Table.Th>Time</Table.Th>
                          <Table.Th>Action</Table.Th>
                          <Table.Th>Actor</Table.Th>
                          <Table.Th>Details</Table.Th>
                        </Table.Tr>
                      </Table.Thead>
                      <Table.Tbody>
                        {auditEvents.map((ev) => (
                          <Table.Tr key={ev.eventId}>
                            <Table.Td style={{ whiteSpace: 'nowrap' }}>
                              {new Date(ev.occurredAt).toLocaleString()}
                            </Table.Td>
                            <Table.Td>
                              <Badge
                                size="xs"
                                variant="light"
                                color={
                                  ev.action.includes('DENIED') ||
                                  ev.action.includes('VIOLATION') ||
                                  ev.action.includes('DELETE')
                                    ? 'red'
                                    : ev.action.includes('MASK')
                                      ? 'teal'
                                      : 'indigo'
                                }
                              >
                                {ev.action}
                              </Badge>
                            </Table.Td>
                            <Table.Td>{ev.actorEmail || ev.actorId || 'system'}</Table.Td>
                            <Table.Td ff="monospace" c="dimmed">
                              {ev.metadata && Object.keys(ev.metadata).length > 0 ? JSON.stringify(ev.metadata) : '—'}
                            </Table.Td>
                          </Table.Tr>
                        ))}
                      </Table.Tbody>
                    </Table>
                  </ScrollArea>
                )}
              </Stack>
            </Tabs.Panel>
          )}
        </Tabs>
      </Card>

      {/* Lightweight Rename Project Modal */}
      <Modal opened={renameModalOpen} onClose={() => setRenameModalOpen(false)} title="Rename Project" size="sm">
        <Stack gap="sm">
          <Text size="xs" c="dimmed">
            Updates project ID across all metadata tables (files, revisions, memberships, runs, and API tokens)
            transactionally.
          </Text>
          <TextInput
            size="xs"
            label="New Project Name"
            value={renameValue}
            onChange={(e) => setRenameValue(e.currentTarget.value)}
            placeholder="new-project-name"
          />
          <Group justify="flex-end" gap="xs">
            <Button size="xs" variant="default" onClick={() => setRenameModalOpen(false)}>
              Cancel
            </Button>
            <Button
              size="xs"
              loading={renaming}
              disabled={!renameValue.trim() || renameValue.trim() === workspace}
              onClick={handleRename}
            >
              Rename Project
            </Button>
          </Group>
        </Stack>
      </Modal>

      {/* Lightweight Duplicate / Clone Project Modal */}
      <Modal opened={cloneModalOpen} onClose={() => setCloneModalOpen(false)} title="Duplicate Project" size="sm">
        <Stack gap="sm">
          <Text size="xs" c="dimmed">
            Creates a new private copy of <strong>{workspace}</strong>&apos;s YAML, DDLs, and CSVs with you as its
            PROJECT_ADMIN.
          </Text>
          <TextInput
            size="xs"
            label="New Copy Name"
            value={cloneValue}
            onChange={(e) => setCloneValue(e.currentTarget.value)}
            placeholder={`${workspace}-copy`}
          />
          <Group justify="flex-end" gap="xs">
            <Button size="xs" variant="default" onClick={() => setCloneModalOpen(false)}>
              Cancel
            </Button>
            <Button size="xs" color="indigo" loading={cloning} disabled={!cloneValue.trim()} onClick={handleClone}>
              Duplicate Project
            </Button>
          </Group>
        </Stack>
      </Modal>
    </Stack>
  );
}
