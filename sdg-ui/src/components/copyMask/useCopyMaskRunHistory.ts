import { useEffect, useState } from 'react';
import { api } from '../../api';
import { isCopyMaskRun, type RunStatusResponse } from '../../types';

const ACTIVE_STATUSES = new Set(['RUNNING', 'PENDING', 'QUEUED', 'CANCELLING']);

/**
 * Fetches recent Copy & Mask runs for the active workspace and rehydrates any
 * in-flight migration if the user navigated away and returned.
 * Kept separate from useCopyMaskWorkflow.ts to respect the 550 LOC hygiene ceiling.
 */
export function useCopyMaskRunHistory(
  workspace: string,
  enabled: boolean,
  activeRun: RunStatusResponse | null,
  setActiveRun: (run: RunStatusResponse | null) => void
) {
  const [recentRuns, setRecentRuns] = useState<RunStatusResponse[]>([]);
  const activeRunId = activeRun?.runId ?? null;
  const activeRunStatus = activeRun?.status ?? null;
  const refreshKey = `${activeRunId ?? ''}:${activeRunStatus ?? ''}`;

  useEffect(() => {
    void refreshKey;
    if (!enabled || !workspace || typeof api.listWorkspaceRuns !== 'function') {
      setRecentRuns([]);
      return;
    }
    let cancelled = false;
    api
      .listWorkspaceRuns(workspace)
      .then((runs) => {
        if (cancelled || !Array.isArray(runs)) return;
        const maskRuns = runs.filter(isCopyMaskRun).slice(0, 10);
        setRecentRuns(maskRuns);
        if (!activeRunId) {
          const inFlight = maskRuns.find((r) => ACTIVE_STATUSES.has(r.status));
          if (inFlight) setActiveRun(inFlight);
        }
      })
      .catch(() => {
        // Non-fatal: history popover simply stays empty if the runs endpoint is unavailable.
      });
    return () => {
      cancelled = true;
    };
  }, [workspace, enabled, activeRunId, setActiveRun, refreshKey]);

  return { recentRuns };
}
