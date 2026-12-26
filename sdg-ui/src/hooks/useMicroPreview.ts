import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../api';
import type { MicroPreviewResult, TableConfig } from '../types';

export interface UseMicroPreviewOptions {
  workspace: string;
  focusTable: string;
  tableConfig: TableConfig;
  seed?: number | null;
  rows?: number;
  includeSavedBaseline?: boolean;
  enabled?: boolean;
  debounceMs?: number;
}

export interface UseMicroPreviewResult {
  data: MicroPreviewResult | null;
  loading: boolean;
  error: string | null;
  refresh: () => void;
}

/**
 * 250 ms debounced single-table micro-diff preview hook backed by {@code POST /preview/micro}.
 * Serializes only the focused {@link TableConfig} (never the full {@code ProjectConfig}) and cancels
 * superseded in-flight requests via {@link AbortController}.
 */
export function useMicroPreview({
  workspace,
  focusTable,
  tableConfig,
  seed,
  rows = 5,
  includeSavedBaseline = true,
  enabled = true,
  debounceMs = 250,
}: UseMicroPreviewOptions): UseMicroPreviewResult {
  const [data, setData] = useState<MicroPreviewResult | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [refreshTick, setRefreshTick] = useState(0);

  const tableSig = useMemo(() => JSON.stringify(tableConfig), [tableConfig]);
  const tableConfigRef = useRef(tableConfig);
  tableConfigRef.current = tableConfig;
  const prevScopeRef = useRef(`${workspace}::${focusTable}`);
  const abortRef = useRef<AbortController | null>(null);

  const refresh = useCallback(() => {
    setRefreshTick((t) => t + 1);
  }, []);

  useEffect(() => {
    const scopeKey = `${workspace}::${focusTable}`;
    if (prevScopeRef.current !== scopeKey) {
      prevScopeRef.current = scopeKey;
      setData(null);
      setError(null);
    }

    if (!enabled || !workspace || !focusTable) {
      abortRef.current?.abort();
      setLoading(false);
      return;
    }
    if (!tableSig || refreshTick < 0) return;

    const controller = new AbortController();
    abortRef.current?.abort();
    abortRef.current = controller;

    const timer = window.setTimeout(async () => {
      setLoading(true);
      setError(null);
      try {
        const res = await api.microPreview(
          workspace,
          {
            focusTable,
            tableConfigOverride: tableConfigRef.current,
            includeSavedBaseline,
            seed,
            rows,
          },
          controller.signal
        );
        if (!controller.signal.aborted) {
          setData(res);
          setError(null);
        }
      } catch (err) {
        if (!controller.signal.aborted && (err as Error)?.name !== 'AbortError') {
          setError(err instanceof Error ? err.message : String(err));
        }
      } finally {
        if (abortRef.current === controller && !controller.signal.aborted) {
          setLoading(false);
        }
      }
    }, debounceMs);

    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [enabled, workspace, focusTable, tableSig, seed, rows, includeSavedBaseline, debounceMs, refreshTick]);

  return { data, loading, error, refresh };
}
