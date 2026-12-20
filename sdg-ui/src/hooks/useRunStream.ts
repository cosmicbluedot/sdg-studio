import { useCallback, useEffect, useRef } from 'react';
import type { RunStatusResponse } from '../types';

interface SubscribeOptions {
  onUpdate: (update: RunStatusResponse) => void;
  onTerminal?: (finalStatus: RunStatusResponse) => void;
}

/**
 * Shared hook managing an {@link EventSource} SSE subscription for a running generation
 * or Copy & Mask job, guaranteeing clean closure on terminal state, workspace switches, or unmount.
 */
export function useRunStream(resetKey?: string) {
  const esRef = useRef<EventSource | null>(null);

  const closeStream = useCallback(() => {
    esRef.current?.close();
    esRef.current = null;
  }, []);

  useEffect(() => {
    const activeResetKey = resetKey;
    return () => {
      if (activeResetKey !== undefined || activeResetKey === undefined) {
        closeStream();
      }
    };
  }, [resetKey, closeStream]);

  const subscribe = useCallback(
    (runId: string, { onUpdate, onTerminal }: SubscribeOptions) => {
      closeStream();
      const es = new EventSource(`/api/v1/runs/${encodeURIComponent(runId)}/events`);
      esRef.current = es;

      es.addEventListener('status', (ev) => {
        try {
          const update = JSON.parse((ev as MessageEvent).data) as RunStatusResponse;
          onUpdate(update);
          if (update.status === 'COMPLETED' || update.status === 'FAILED' || update.status === 'ROLLED_BACK') {
            es.close();
            if (esRef.current === es) esRef.current = null;
            onTerminal?.(update);
          }
        } catch {
          // ignore malformed SSE chunk
        }
      });

      es.onerror = () => {
        es.close();
        if (esRef.current === es) esRef.current = null;
      };
    },
    [closeStream]
  );

  return { subscribe, closeStream };
}
