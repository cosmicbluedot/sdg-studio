import type { RunStatusResponse } from '../../types';
import { StudioConfirmModal } from '../ui';

interface RunPanelConfirmModalsProps {
  confirmCleanOpen: boolean;
  cleanLoadTargetNames: string[];
  launching: boolean;
  onCloseClean: () => void;
  onConfirmClean: () => Promise<void>;
  pendingRollbackRun: RunStatusResponse | null;
  rollingBack: boolean;
  onCloseRollback: () => void;
  onConfirmRollback: (run: RunStatusResponse) => Promise<void>;
}

export function RunPanelConfirmModals({
  confirmCleanOpen,
  cleanLoadTargetNames,
  launching,
  onCloseClean,
  onConfirmClean,
  pendingRollbackRun,
  rollingBack,
  onCloseRollback,
  onConfirmRollback,
}: RunPanelConfirmModalsProps) {
  return (
    <>
      <StudioConfirmModal
        opened={confirmCleanOpen}
        onClose={onCloseClean}
        title="Confirm Clean & Load Run"
        description={`Clean & Load mode will delete existing rows before inserting generated data on: ${cleanLoadTargetNames.join(', ')}.`}
        confirmLabel="Confirm & Run"
        confirmColor="red"
        loading={launching}
        onConfirm={onConfirmClean}
      />

      <StudioConfirmModal
        opened={pendingRollbackRun != null}
        onClose={onCloseRollback}
        title="Confirm Run Rollback"
        description={`Surgically delete all synthetic rows recorded by run ${pendingRollbackRun?.runId ?? ''} across ${(pendingRollbackRun?.manifestDataSources ?? ['default']).join(', ')}?`}
        confirmLabel="Rollback Run"
        confirmColor="red"
        loading={rollingBack}
        onConfirm={async () => {
          const target = pendingRollbackRun;
          onCloseRollback();
          if (target) await onConfirmRollback(target);
        }}
      />
    </>
  );
}
