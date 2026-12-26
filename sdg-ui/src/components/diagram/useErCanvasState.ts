import { useCallback, useEffect, useState } from 'react';

export function useErCanvasInteractions() {
  const [direction, setDirection] = useState<'LR' | 'TD'>('LR');
  const [showRulesOverlay, setShowRulesOverlay] = useState(true);
  const [showColumnLabels, setShowColumnLabels] = useState(false);
  const [expandedTables, setExpandedTables] = useState<Set<string>>(() => new Set());
  const [collapsedGroups, setCollapsedGroups] = useState<Set<string>>(() => new Set());
  const [expandedHubWires, setExpandedHubWires] = useState<Set<string>>(() => new Set());
  const [lineageCone, setLineageCone] = useState<{ anchorId: string; hops: 1 | 2 } | null>(null);
  const [backTrailId, setBackTrailId] = useState<string | null>(null);

  const toggleExpandTable = useCallback((nodeId: string) => {
    setExpandedTables((prev) => {
      const next = new Set(prev);
      if (next.has(nodeId)) next.delete(nodeId);
      else next.add(nodeId);
      return next;
    });
  }, []);

  const toggleGroup = useCallback((groupKey: string) => {
    setCollapsedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(groupKey)) next.delete(groupKey);
      else next.add(groupKey);
      return next;
    });
  }, []);

  const toggleHubWires = useCallback((hubId: string) => {
    setExpandedHubWires((prev) => {
      const next = new Set(prev);
      if (next.has(hubId)) next.delete(hubId);
      else next.add(hubId);
      return next;
    });
  }, []);

  const resetViewState = useCallback(() => {
    setLineageCone(null);
    setCollapsedGroups(new Set());
    setExpandedHubWires(new Set());
    setBackTrailId(null);
  }, []);

  return {
    direction,
    setDirection,
    showRulesOverlay,
    setShowRulesOverlay,
    showColumnLabels,
    setShowColumnLabels,
    expandedTables,
    collapsedGroups,
    setCollapsedGroups,
    expandedHubWires,
    lineageCone,
    setLineageCone,
    backTrailId,
    setBackTrailId,
    toggleExpandTable,
    toggleGroup,
    toggleHubWires,
    resetViewState,
  };
}

export function computeUnionBounds(
  boundsMap: Map<string, { x: number; y: number; width: number; height: number }>
): { x: number; y: number; width: number; height: number } | null {
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  for (const b of boundsMap.values()) {
    minX = Math.min(minX, b.x);
    minY = Math.min(minY, b.y);
    maxX = Math.max(maxX, b.x + b.width);
    maxY = Math.max(maxY, b.y + b.height);
  }
  if (!Number.isFinite(minX)) return null;
  return { x: minX, y: minY, width: Math.max(400, maxX - minX), height: Math.max(300, maxY - minY) };
}

export function useErSpotlightShortcut(
  inputRef: { current: HTMLInputElement | null },
  actions?: { onFitAll?: () => void; onToggleCone?: () => void }
) {
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      const inInput = target && ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName);
      const inDialog = Boolean(target?.closest?.('[role="dialog"]'));
      if (e.key === 'f' && (e.metaKey || e.ctrlKey)) {
        if (inputRef.current) {
          e.preventDefault();
          inputRef.current.focus();
        }
        return;
      }
      if (inInput || inDialog) return;
      if (e.key === '/') {
        if (inputRef.current) {
          e.preventDefault();
          inputRef.current.focus();
        }
      } else if (e.key === '0' && !e.metaKey && !e.ctrlKey && !e.altKey) {
        if (actions?.onFitAll) {
          e.preventDefault();
          actions.onFitAll();
        }
      } else if ((e.key === 'f' || e.key === 'F') && !e.metaKey && !e.ctrlKey && !e.altKey) {
        if (actions?.onToggleCone) {
          e.preventDefault();
          actions.onToggleCone();
        }
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [inputRef, actions?.onFitAll, actions?.onToggleCone]);
}
