import { HighlightStyle, syntaxHighlighting } from '@codemirror/language';
import { PostgreSQL, sql } from '@codemirror/lang-sql';
import { Compartment, EditorState } from '@codemirror/state';
import { oneDark } from '@codemirror/theme-one-dark';
import { EditorView, keymap } from '@codemirror/view';
import { tags } from '@lezer/highlight';
import { useMantineColorScheme } from '@mantine/core';
import { basicSetup } from 'codemirror';
import { useEffect, useRef } from 'react';

interface SqlCodeEditorProps {
  value: string;
  schema?: Record<string, string[]>;
  onChange: (val: string) => void;
  onRunQuery: (sqlText: string) => void;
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
    padding: '8px 0',
  },
  '.cm-gutters': {
    borderRight: '1px solid var(--sdg-border)',
  },
});

const lightSqlTheme = EditorView.theme(
  {
    '&': {
      backgroundColor: '#ffffff',
      color: '#0f172a',
    },
    '.cm-content': {
      caretColor: '#0f172a',
    },
    '.cm-gutters': {
      backgroundColor: '#f8fafc',
      color: '#475569',
    },
    '.cm-activeLine': {
      backgroundColor: '#f1f5f9',
    },
    '.cm-activeLineGutter': {
      backgroundColor: '#e2e8f0',
      color: '#0f172a',
    },
  },
  { dark: false }
);

const lightSqlHighlightStyle = HighlightStyle.define([
  {
    tag: [tags.keyword, tags.operatorKeyword, tags.controlKeyword, tags.definitionKeyword, tags.modifier],
    color: '#1d4ed8',
    fontWeight: '600',
  },
  { tag: [tags.string, tags.special(tags.string), tags.docString, tags.character], color: '#991b1b' },
  { tag: [tags.number, tags.integer, tags.float, tags.bool, tags.null, tags.atom, tags.literal], color: '#0f766e' },
  { tag: [tags.comment, tags.lineComment, tags.blockComment, tags.docComment], color: '#475569', fontStyle: 'italic' },
  {
    tag: [
      tags.name,
      tags.variableName,
      tags.propertyName,
      tags.labelName,
      tags.typeName,
      tags.operator,
      tags.punctuation,
    ],
    color: '#0f172a',
  },
]);

const lightThemeExtension = [lightSqlTheme, syntaxHighlighting(lightSqlHighlightStyle)];

export function SqlCodeEditor({
  value,
  schema,
  onChange,
  onRunQuery,
  minHeight = 130,
  maxHeight = 220,
}: SqlCodeEditorProps) {
  const { colorScheme } = useMantineColorScheme();
  const hostRef = useRef<HTMLDivElement | null>(null);
  const viewRef = useRef<EditorView | null>(null);
  const themeCompartment = useRef(new Compartment()).current;
  const sqlCompartment = useRef(new Compartment()).current;
  const onChangeRef = useRef(onChange);
  const onRunQueryRef = useRef(onRunQuery);
  const initialValueRef = useRef(value);
  const initialColorSchemeRef = useRef(colorScheme);
  const initialSchemaRef = useRef(schema);
  onChangeRef.current = onChange;
  onRunQueryRef.current = onRunQuery;
  initialValueRef.current = value;
  initialColorSchemeRef.current = colorScheme;
  initialSchemaRef.current = schema;

  useEffect(() => {
    if (!hostRef.current) return;
    const heightTheme = EditorView.theme({
      '.cm-scroller': { minHeight: `${minHeight}px`, maxHeight: `${maxHeight}px` },
    });
    const state = EditorState.create({
      doc: initialValueRef.current,
      extensions: [
        basicSetup,
        sqlCompartment.of(sql({ dialect: PostgreSQL, schema: initialSchemaRef.current })),
        baseTheme,
        heightTheme,
        themeCompartment.of(initialColorSchemeRef.current === 'dark' ? oneDark : lightThemeExtension),
        keymap.of([
          {
            key: 'Mod-Enter',
            run: (view) => {
              onRunQueryRef.current(view.state.doc.toString());
              return true;
            },
          },
          {
            key: 'Shift-Mod-Enter',
            run: (view) => {
              const sel = view.state.selection.main;
              const selected = sel.empty ? view.state.doc.toString() : view.state.sliceDoc(sel.from, sel.to);
              onRunQueryRef.current(selected);
              return true;
            },
          },
        ]),
        EditorView.contentAttributes.of({ 'aria-label': 'SQL Workbench query editor' }),
        EditorView.updateListener.of((update) => {
          if (update.docChanged) {
            onChangeRef.current(update.state.doc.toString());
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
  }, [minHeight, maxHeight, themeCompartment, sqlCompartment]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view) return;
    view.dispatch({
      effects: themeCompartment.reconfigure(colorScheme === 'dark' ? oneDark : lightThemeExtension),
    });
  }, [colorScheme, themeCompartment]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view) return;
    view.dispatch({
      effects: sqlCompartment.reconfigure(sql({ dialect: PostgreSQL, schema })),
    });
  }, [schema, sqlCompartment]);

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

  return <div ref={hostRef} data-testid="sql-code-editor" />;
}
