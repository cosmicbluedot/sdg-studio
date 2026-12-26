import { Badge, Button, FileButton, Group, Stack, Tabs } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Copy, Download, Edit3, History, PlugZap, Settings, Upload, Users } from 'lucide-react';
import { useCallback, useEffect, useState } from 'react';
import { api } from '../api';
import type {
  AdminUserRecord,
  AuditEvent,
  MembershipRecord,
  ProjectConfig,
  RoleCapabilityRow,
  TeamRecord,
} from '../types';
import { roleBadgeColor } from '../utils/projectHelpers';
import { ProjectAccessTab } from './settings/ProjectAccessTab';
import { ProjectAuditTab } from './settings/ProjectAuditTab';
import { ProjectDriversTab } from './settings/ProjectDriversTab';
import { ProjectGeneralTab } from './settings/ProjectGeneralTab';
import { ProjectWorkspaceModals } from './settings/ProjectWorkspaceModals';
import { StudioPageHeader } from './ui';

export type SettingsViewTab = 'general' | 'access' | 'drivers' | 'audit';

interface ProjectSettingsViewProps {
  workspace: string;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit: boolean;
  hideInlineSaveActions?: boolean;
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

export function ProjectSettingsView({
  workspace,
  config,
  isDirty,
  canEdit,
  hideInlineSaveActions = false,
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
  const [loading, setLoading] = useState(true);
  const [memberships, setMemberships] = useState<MembershipRecord[]>([]);
  const [roleCapabilities, setRoleCapabilities] = useState<RoleCapabilityRow[]>([]);
  const [users, setUsers] = useState<AdminUserRecord[]>([]);
  const [teams, setTeams] = useState<TeamRecord[]>([]);
  const [auditEvents, setAuditEvents] = useState<AuditEvent[]>([]);

  // Compact Rename / Clone modals
  const [renameModalOpen, setRenameModalOpen] = useState(false);
  const [renameValue, setRenameValue] = useState(workspace);
  const [renaming, setRenaming] = useState(false);
  const [cloneModalOpen, setCloneModalOpen] = useState(false);
  const [cloneValue, setCloneValue] = useState(`${workspace}-copy`);
  const [cloning, setCloning] = useState(false);

  useEffect(() => {
    setActiveTab(initialTab);
  }, [initialTab]);

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [mRes, uRes, tRes, aRes] = await Promise.all([
        api.listMemberships(workspace),
        canManage ? api.listUsers().catch(() => []) : Promise.resolve([]),
        canManage ? api.listTeams().catch(() => []) : Promise.resolve([]),
        canManage ? api.listWorkspaceAudit(workspace, 500).catch(() => []) : Promise.resolve([]),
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

  const reloadAudit = useCallback(async () => {
    if (!canManage) return;
    try {
      const aRes = await api.listWorkspaceAudit(workspace, 500);
      setAuditEvents(aRes);
    } catch {
      // Keep existing audit events if background refresh fails
    }
  }, [workspace, canManage]);

  useEffect(() => {
    setRenameValue(workspace);
    setCloneValue(`${workspace}-copy`);
    void loadAll();
  }, [workspace, loadAll]);

  useEffect(() => {
    if (activeTab === 'audit' && canManage) {
      void reloadAudit();
    }
  }, [activeTab, canManage, reloadAudit]);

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

  return (
    <Stack gap="md">
      <StudioPageHeader
        title="Settings & Access"
        workspace={workspace}
        subtitle="Configure project generation defaults, manage project actions, control project access, and review security audit events."
        badges={
          <Badge size="xs" variant="dot" color={roleBadgeColor(myRole)}>
            {myRole}
          </Badge>
        }
        actions={
          <Group gap="xs" wrap="wrap">
            {canManage && (
              <Button
                size="xs"
                variant="default"
                leftSection={<Edit3 size={13} aria-hidden="true" />}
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
                leftSection={<Copy size={13} aria-hidden="true" />}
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
              leftSection={<Download size={13} aria-hidden="true" />}
            >
              Export (.zip)
            </Button>
            {canCreateProject && (
              <FileButton accept=".zip,application/zip" onChange={onImportZip}>
                {(props) => (
                  <Button {...props} size="xs" variant="default" leftSection={<Upload size={13} aria-hidden="true" />}>
                    Import (.zip)
                  </Button>
                )}
              </FileButton>
            )}
          </Group>
        }
      />

      <Tabs value={activeTab} onChange={(v) => setActiveTab(v ?? 'general')}>
        <Tabs.List className="sdg-tabs-strip" mb="md">
          <Tabs.Tab value="general" leftSection={<Settings size={14} aria-hidden="true" />}>
            General &amp; Defaults
          </Tabs.Tab>
          <Tabs.Tab value="access" leftSection={<Users size={14} aria-hidden="true" />}>
            Members &amp; Access ({memberships.length})
          </Tabs.Tab>
          <Tabs.Tab value="drivers" leftSection={<PlugZap size={14} aria-hidden="true" />}>
            JDBC Drivers
          </Tabs.Tab>
          {canManage && (
            <Tabs.Tab value="audit" leftSection={<History size={14} aria-hidden="true" />}>
              Audit Log ({auditEvents.length})
            </Tabs.Tab>
          )}
        </Tabs.List>

        <Tabs.Panel value="general">
          <ProjectGeneralTab
            workspace={workspace}
            config={config}
            isDirty={isDirty}
            canEdit={canEdit}
            hideInlineSaveActions={hideInlineSaveActions}
            canManage={canManage}
            allowProjectDelete={allowProjectDelete}
            onConfigChange={onConfigChange}
            onSaveConfig={onSaveConfig}
            onRevertConfig={onRevertConfig}
            onRequestDelete={onRequestDelete}
          />
        </Tabs.Panel>

        <Tabs.Panel value="access">
          <ProjectAccessTab
            workspace={workspace}
            canManage={canManage}
            loading={loading}
            memberships={memberships}
            roleCapabilities={roleCapabilities}
            users={users}
            teams={teams}
            onReload={loadAll}
          />
        </Tabs.Panel>

        <Tabs.Panel value="drivers">
          <ProjectDriversTab active={activeTab === 'drivers'} />
        </Tabs.Panel>

        {canManage && (
          <Tabs.Panel value="audit">
            <ProjectAuditTab workspace={workspace} auditEvents={auditEvents} />
          </Tabs.Panel>
        )}
      </Tabs>

      <ProjectWorkspaceModals
        workspace={workspace}
        renameModalOpen={renameModalOpen}
        renameValue={renameValue}
        renaming={renaming}
        onRenameValueChange={setRenameValue}
        onRenameSubmit={handleRename}
        onRenameClose={() => setRenameModalOpen(false)}
        cloneModalOpen={cloneModalOpen}
        cloneValue={cloneValue}
        cloning={cloning}
        onCloneValueChange={setCloneValue}
        onCloneSubmit={handleClone}
        onCloneClose={() => setCloneModalOpen(false)}
      />
    </Stack>
  );
}
