import { useCallback, useRef, useState } from 'react';
import { api } from '../api';
import type { CompileRuleResponse, ProjectConfig } from '../types';

export interface RuleCompileState {
  opened: boolean;
  prompt: string;
  loading: boolean;
  error: string | null;
  result: CompileRuleResponse | null;
}

const INITIAL_STATE: RuleCompileState = {
  opened: false,
  prompt: '',
  loading: false,
  error: null,
  result: null,
};

export function useRuleCompileModal() {
  const [state, setState] = useState<RuleCompileState>(INITIAL_STATE);
  const abortRef = useRef<AbortController | null>(null);

  const compile = useCallback(
    async (prompt: string, workspace: string | null, tableHint: string | null, draftConfig: ProjectConfig | null) => {
      if (!workspace || !prompt.trim()) return;
      abortRef.current?.abort();
      const ctrl = new AbortController();
      abortRef.current = ctrl;

      setState({
        opened: true,
        prompt: prompt.trim(),
        loading: true,
        error: null,
        result: null,
      });

      try {
        const result = await api.compileRule(workspace, { prompt: prompt.trim(), tableHint, draftConfig }, ctrl.signal);
        setState({
          opened: true,
          prompt: prompt.trim(),
          loading: false,
          error: null,
          result,
        });
      } catch (e) {
        if ((e as Error)?.name === 'AbortError') return;
        setState({
          opened: true,
          prompt: prompt.trim(),
          loading: false,
          error: e instanceof Error ? e.message : String(e),
          result: null,
        });
      }
    },
    []
  );

  const close = useCallback(() => {
    abortRef.current?.abort();
    setState(INITIAL_STATE);
  }, []);

  return { state, compile, close };
}
