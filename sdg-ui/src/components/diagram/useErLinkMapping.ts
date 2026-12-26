import { notifications } from '@mantine/notifications';
import type { Connection } from '@xyflow/react';
import { useCallback, useState } from 'react';
import { api } from '../../api';
import type { TableDef } from '../../types';
import type { LinkDraft } from './ErInspectorDrawer';
import { parseColFromHandle } from './erGraphMetrics';

interface UseErLinkMappingParams {
  workspace: string;
  tableById: Map<string, TableDef>;
  onMappingCreated: () => Promise<void>;
}

export function useErLinkMapping({ workspace, tableById, onMappingCreated }: UseErLinkMappingParams) {
  const [linkDraft, setLinkDraft] = useState<LinkDraft | null>(null);
  const [linkName, setLinkName] = useState('');
  const [linkParentCols, setLinkParentCols] = useState<string[]>([]);
  const [linkChildCols, setLinkChildCols] = useState<string[]>([]);
  const [linkSaving, setLinkSaving] = useState(false);

  const handleConnect = useCallback(
    (conn: Connection) => {
      if (!conn.source || !conn.target || conn.source === conn.target) return;
      const srcDef = tableById.get(conn.source);
      const tgtDef = tableById.get(conn.target);
      if (!srcDef || !tgtDef) return;

      const srcCol = parseColFromHandle(conn.sourceHandle);
      const tgtCol = parseColFromHandle(conn.targetHandle);

      const isSrcPk = srcCol != null && srcDef.primaryKeyColumns.some((p) => p.toUpperCase() === srcCol.toUpperCase());
      const isTgtPk = tgtCol != null && tgtDef.primaryKeyColumns.some((p) => p.toUpperCase() === tgtCol.toUpperCase());
      const flipToTargetAsParent = isTgtPk && !isSrcPk;

      const parentId = flipToTargetAsParent ? conn.target : conn.source;
      const childId = flipToTargetAsParent ? conn.source : conn.target;
      const parentDef = flipToTargetAsParent ? tgtDef : srcDef;
      const childDef = flipToTargetAsParent ? srcDef : tgtDef;
      let parentCol = flipToTargetAsParent ? tgtCol : srcCol;
      let childCol = flipToTargetAsParent ? srcCol : tgtCol;

      if (!parentCol && !childCol) {
        const shared = childDef.columns.find((cc) =>
          parentDef.columns.some((pc) => pc.name.toLowerCase() === cc.name.toLowerCase())
        );
        if (shared) {
          childCol = shared.name;
          parentCol =
            parentDef.columns.find((pc) => pc.name.toLowerCase() === shared.name.toLowerCase())?.name ?? shared.name;
        }
      }

      setLinkDraft({ parentId, childId });
      setLinkName(`MAP_${childDef.id.name.toUpperCase()}_TO_${parentDef.id.name.toUpperCase()}`);
      setLinkParentCols(parentCol ? [parentCol] : []);
      setLinkChildCols(childCol ? [childCol] : []);
    },
    [tableById]
  );

  const handleSwapLinkDirection = useCallback(() => {
    if (!linkDraft) return;
    const newParentId = linkDraft.childId;
    const newChildId = linkDraft.parentId;
    const newParentDef = tableById.get(newParentId);
    const newChildDef = tableById.get(newChildId);
    setLinkDraft({ parentId: newParentId, childId: newChildId });
    setLinkParentCols(linkChildCols);
    setLinkChildCols(linkParentCols);
    if (newParentDef && newChildDef) {
      setLinkName(`MAP_${newChildDef.id.name.toUpperCase()}_TO_${newParentDef.id.name.toUpperCase()}`);
    }
  }, [linkDraft, linkChildCols, linkParentCols, tableById]);

  const handleSaveDraggedLink = useCallback(async () => {
    if (!linkDraft || linkChildCols.length === 0 || linkChildCols.length !== linkParentCols.length) return;
    setLinkSaving(true);
    try {
      await api.addMapping(workspace, {
        name: linkName.trim() || `MAP_${Date.now()}`,
        sourceTable: linkDraft.childId,
        sourceColumns: linkChildCols,
        targetTable: linkDraft.parentId,
        targetColumns: linkParentCols,
      });
      setLinkDraft(null);
      notifications.show({
        title: 'Relationship linked',
        message: 'Added mapping to schema dependency graph.',
        color: 'teal',
      });
      await onMappingCreated();
    } catch (e) {
      notifications.show({ title: 'Could not link tables', message: String(e), color: 'red' });
    } finally {
      setLinkSaving(false);
    }
  }, [workspace, linkDraft, linkName, linkParentCols, linkChildCols, onMappingCreated]);

  return {
    linkDraft,
    linkName,
    linkParentCols,
    linkChildCols,
    linkSaving,
    setLinkDraft,
    setLinkName,
    setLinkParentCols,
    setLinkChildCols,
    handleConnect,
    handleSwapLinkDirection,
    handleSaveDraggedLink,
  };
}
