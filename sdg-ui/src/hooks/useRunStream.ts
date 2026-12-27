import { startTransition, useCallback, useEffect, useRef } from 'react';
import type { RunStatusResponse } from '../types';

export const RUN_STREAM_COALESCE_MS = 250;
export const RUN_STREAM_RING_CAPACITY = 120;

const TERMINAL_RUN_STATUSES = new Set(['COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED', 'ROLLED_BACK', 'REJECTED']);

interface SubscribeOptions {
  onUpdate: (update: RunStatusResponse) => void;
  onTerminal?: (finalStatus: RunStatusResponse) => void;
  onThroughputSample?: (samples: Float64Array, count: number, head: number) => void;
}

/**
 * Shared hook managing an {@link EventSource} SSE subscription for a running generation
 * or Copy & Mask job, coalescing burst updates at {@code <= 4 Hz} (leading + trailing >= 250 ms),
 * recording a 120-tick {@link Float64Array} throughput ring buffer, and guaranteeing clean closure
 * on terminal states, workspace switches, or unmount.
 */
export function useRunStream(resetKey?: string) {
  const esRef = useRef<EventSource | null>(null);
  const trailingTimerRef = useRef<number | null>(null);
  const pendingUpdateRef = useRef<RunStatusResponse | null>(null);
  const lastFlushTimeRef = useRef<number>(0);
  const hasEmittedFirstRef = useRef<boolean>(false);

  const throughputHistoryRef = useRef<Float64Array>(new Float64Array(RUN_STREAM_RING_CAPACITY));
  const throughputHeadRef = useRef<number>(0);
  const throughputLengthRef = useRef<number>(0);
  const prevRowSampleRef = useRef<{ rows: number; ts: number } | null>(null);

  const clearPendingTimer = useCallback(() => {
    if (trailingTimerRef.current !== null) {
      window.clearTimeout(trailingTimerRef.current);
      trailingTimerRef.current = null;
    }
    pendingUpdateRef.current = null;
  }, []);

  const closeStream = useCallback(() => {
    clearPendingTimer();
    esRef.current?.close();
    esRef.current = null;
  }, [clearPendingTimer]);

  const resetThroughputRing = useCallback(() => {
    throughputHistoryRef.current.fill(0);
    throughputHeadRef.current = 0;
    throughputLengthRef.current = 0;
    prevRowSampleRef.current = null;
  }, []);

  const getThroughputSamples = useCallback((): number[] => {
    const len = throughputLengthRef.current;
    if (len === 0) return [];
    const buf = throughputHistoryRef.current;
    const head = throughputHeadRef.current;
    const start = len < RUN_STREAM_RING_CAPACITY ? 0 : head;
    const out = new Array<number>(len);
    for (let i = 0; i < len; i++) {
      out[i] = buf[(start + i) % RUN_STREAM_RING_CAPACITY];
    }
    return out;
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
    (runId: string, { onUpdate, onTerminal, onThroughputSample }: SubscribeOptions) => {
      closeStream();
      resetThroughputRing();
      hasEmittedFirstRef.current = false;
      lastFlushTimeRef.current = 0;

      const es = new EventSource(`/api/v1/runs/${encodeURIComponent(runId)}/events`);
      esRef.current = es;

      es.addEventListener('status', (ev) => {
        let update: RunStatusResponse;
        try {
          update = JSON.parse((ev as MessageEvent).data) as RunStatusResponse;
        } catch {
          return;
        }

        const now = Date.now();
        const prev = prevRowSampleRef.current;
        if (prev && now > prev.ts && update.rowsEmitted >= prev.rows) {
          const rate = ((update.rowsEmitted - prev.rows) * 1000) / (now - prev.ts);
          const head = throughputHeadRef.current;
          throughputHistoryRef.current[head] = rate;
          throughputHeadRef.current = (head + 1) % RUN_STREAM_RING_CAPACITY;
          if (throughputLengthRef.current < RUN_STREAM_RING_CAPACITY) {
            throughputLengthRef.current += 1;
          }
          onThroughputSample?.(throughputHistoryRef.current, throughputLengthRef.current, throughputHeadRef.current);
        }
        prevRowSampleRef.current = { rows: update.rowsEmitted, ts: now };

        if (TERMINAL_RUN_STATUSES.has(update.status)) {
          clearPendingTimer();
          lastFlushTimeRef.current = now;
          hasEmittedFirstRef.current = true;
          onUpdate(update);
          es.close();
          if (esRef.current === es) esRef.current = null;
          onTerminal?.(update);
          return;
        }

        const elapsed = now - lastFlushTimeRef.current;
        if (!hasEmittedFirstRef.current || elapsed >= RUN_STREAM_COALESCE_MS) {
          clearPendingTimer();
          hasEmittedFirstRef.current = true;
          lastFlushTimeRef.current = now;
          onUpdate(update);
          return;
        }

        pendingUpdateRef.current = update;
        if (trailingTimerRef.current === null) {
          const delay = Math.max(1, RUN_STREAM_COALESCE_MS - elapsed);
          trailingTimerRef.current = window.setTimeout(() => {
            trailingTimerRef.current = null;
            const pending = pendingUpdateRef.current;
            pendingUpdateRef.current = null;
            if (!pending || esRef.current !== es) return;
            lastFlushTimeRef.current = Date.now();
            startTransition(() => {
              onUpdate(pending);
            });
          }, delay);
        }
      });

      es.onerror = () => {
        clearPendingTimer();
        es.close();
        if (esRef.current === es) esRef.current = null;
      };
    },
    [closeStream, clearPendingTimer, resetThroughputRing]
  );

  return {
    subscribe,
    closeStream,
    throughputHistoryRef,
    throughputLengthRef,
    throughputHeadRef,
    getThroughputSamples,
  };
}
