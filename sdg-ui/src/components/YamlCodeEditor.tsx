import { yaml } from '@codemirror/lang-yaml';
import { Compartment, EditorState } from '@codemirror/state';
import { oneDark } from '@codemirror/theme-one-dark';
import { EditorView, keymap } from '@codemirror/view';
import { useMantineColorScheme } from '@mantine/core';
import { basicSetup } from 'codemirror';
import { useEffect, useRef } from 'react';

interface YamlCodeEditorProps {
  value: string;
  readOnly?: boolean;
  onChange?: (val: string) => void;
  onSave?: () => void;
  minHeight?: number;
  maxHeight?: number;
}

const baseTheme = EditorView.theme({
  '&': {
    fontSize: '12.5px',
    fontFamily: '"JetBrains Mono Variable", "JetBrains Mono", ui-monospace, SFMono-Regular, Menlo, monospace',
    border: '1px solid var(--sdg-border)',
    borderRadius: '8px',
    overflow: 'hidden',
  },
  '.cm-scroller': {
    fontFamily: 'inherit',
    lineHeight: '1.55',
    overflow: 'auto',
  },
  '.cm-content': {
    padding: '10px 0',
  },
  '.cm-gutters': {
    borderRight: '1px solid var(--sdg-border)',
  },
});

/**
 * Lazy-loaded CodeMirror 6 YAML editor with syntax highlighting, line numbers,
 * dark/light theme sync, and Cmd/Ctrl+S save shortcut.
 */
export function YamlCodeEditor({
  value,
  readOnly = false,
  onChange,
  onSave,
  minHeight = 360,
  maxHeight = 620,
}: YamlCodeEditorProps) {
  const { colorScheme } = useMantineColorScheme();
  const hostRef = useRef<HTMLDivElement | null>(null);
  const viewRef = useRef<EditorView | null>(null);
  const themeCompartment = useRef(new Compartment()).current;
  const readOnlyCompartment = useRef(new Compartment()).current;
  const onChangeRef = useRef(onChange);
  const onSaveRef = useRef(onSave);
  const initialValueRef = useRef(value);
  const initialColorSchemeRef = useRef(colorScheme);
  const initialReadOnlyRef = useRef(readOnly);
  onChangeRef.current = onChange;
  onSaveRef.current = onSave;
  initialValueRef.current = value;
  initialColorSchemeRef.current = colorScheme;
  initialReadOnlyRef.current = readOnly;

  useEffect(() => {
    if (!hostRef.current) return;
    const heightTheme = EditorView.theme({
      '.cm-scroller': { minHeight: `${minHeight}px`, maxHeight: `${maxHeight}px` },
    });
    const state = EditorState.create({
      doc: initialValueRef.current,
      extensions: [
        basicSetup,
        yaml(),
        baseTheme,
        heightTheme,
        themeCompartment.of(initialColorSchemeRef.current === 'dark' ? oneDark : []),
        readOnlyCompartment.of([
          EditorState.readOnly.of(initialReadOnlyRef.current),
          EditorView.editable.of(!initialReadOnlyRef.current),
        ]),
        keymap.of([
          {
            key: 'Mod-s',
            run: () => {
              onSaveRef.current?.();
              return true;
            },
          },
        ]),
        EditorView.updateListener.of((update) => {
          if (update.docChanged) {
            onChangeRef.current?.(update.state.doc.toString());
          }
        }),
      ],
    });
    const view = new EditorView({ state, parent: hostRef.current });
    viewRef.current = view;
    return () => {
      view.destroy();
      viewRef.current = null;
    };
  }, [minHeight, maxHeight, themeCompartment, readOnlyCompartment]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view) return;
    view.dispatch({
      effects: themeCompartment.reconfigure(colorScheme === 'dark' ? oneDark : []),
    });
  }, [colorScheme, themeCompartment]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view) return;
    view.dispatch({
      effects: readOnlyCompartment.reconfigure([EditorState.readOnly.of(readOnly), EditorView.editable.of(!readOnly)]),
    });
  }, [readOnly, readOnlyCompartment]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view) return;
    const current = view.state.doc.toString();
    if (current !== value) {
      view.dispatch({
        changes: { from: 0, to: current.length, insert: value },
      });
    }
  }, [value]);

  return <div ref={hostRef} data-testid="yaml-code-editor" />;
}
