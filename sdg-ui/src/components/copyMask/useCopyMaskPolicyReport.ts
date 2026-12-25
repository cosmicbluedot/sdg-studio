import { useEffect, useState } from 'react';
import { api } from '../../api';
import type { CopyMaskPolicyReportRequest, PiiPolicyReport } from '../../api/runsApi';
import type { MaskStrategy } from '../../types';

interface UseCopyMaskPolicyReportParams {
  workspace: string;
  enabled: boolean;
  includedTables: string[];
  masksByTable: Record<string, Record<string, MaskStrategy>> | undefined;
  exemptions?: Record<string, Record<string, string>>;
}

export function useCopyMaskPolicyReport({
  workspace,
  enabled,
  includedTables,
  masksByTable,
  exemptions,
}: UseCopyMaskPolicyReportParams) {
  const [reportState, setReportState] = useState<{ workspace: string; report: PiiPolicyReport | null }>({
    workspace,
    report: null,
  });
  const [policyReportLoading, setPolicyReportLoading] = useState(false);

  const payloadJson = JSON.stringify({
    includedTables,
    masksByTable,
    exemptions,
  } satisfies CopyMaskPolicyReportRequest);

  useEffect(() => {
    if (!enabled || !workspace || typeof api.evaluateCopyMaskPolicyReport !== 'function') {
      return;
    }

    const controller = new AbortController();
    const timer = window.setTimeout(async () => {
      setPolicyReportLoading(true);
      try {
        const payload = JSON.parse(payloadJson) as CopyMaskPolicyReportRequest;
        const res = await api.evaluateCopyMaskPolicyReport(workspace, payload, controller.signal);
        if (!controller.signal.aborted) {
          setReportState({
            workspace,
            report: res && Array.isArray(res.findings) ? res : null,
          });
        }
      } catch {
        if (!controller.signal.aborted) {
          setReportState({ workspace, report: null });
        }
      } finally {
        if (!controller.signal.aborted) {
          setPolicyReportLoading(false);
        }
      }
    }, 120);

    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [workspace, enabled, payloadJson]);

  const policyReport = reportState.workspace === workspace ? reportState.report : null;

  return { policyReport, policyReportLoading };
}
