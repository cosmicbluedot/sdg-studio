import { useMemo, useState } from 'react';
import { Group, Select, Switch, Text, TextInput } from '@mantine/core';

export interface ParentColumnSource {
  /** FK source column name on child table (e.g. 'plan_id') */
  fkColumn: string;
  /** Parent table short display name (e.g. 'service_plans') */
  parentName: string;
  /** True for the primary driving parent (#parent['col']), false for secondary FKs (#fk['fkCol']['col']) */
  isDriving: boolean;
  /** Available columns on that parent table */
  columns: string[];
}

interface VisualConditionBuilderProps {
  /** SpEL variable prefix: 'parent' -> #parent['col'] / #fk['fkCol']['col'], 'row' -> #row['col'] */
  variable: 'parent' | 'row';
  /** Flat column names (used when variable === 'row' or single-parent fallback) */
  columns: string[];
  /** Optional multi-parent sources when variable === 'parent' (supports 2+ parent tables!) */
  parentSources?: ParentColumnSource[];
  /** Current SpEL expression value */
  value: string;
  onChange: (nextSpel: string) => void;
  label?: string;
  placeholderValue?: string;
  disabled?: boolean;
}

const OPERATORS = [
  { value: '==', label: 'equals (=)' },
  { value: '!=', label: 'not equals (≠)' },
  { value: '>', label: 'greater than (>)' },
  { value: '>=', label: 'at least (≥)' },
  { value: '<', label: 'less than (<)' },
  { value: '<=', label: 'at most (≤)' },
];

interface ParsedCond {
  /** Encoded dropdown key: 'parent::col' | 'fk::<fkCol>::<col>' | 'row::<col>' */
  colKey: string;
  op: string;
  val: string;
}

function parseSimpleCondition(expr: string, variable: 'parent' | 'row'): ParsedCond | null {
  if (!expr || !expr.trim()) return { colKey: '', op: '==', val: '' };
  const trimmed = expr.trim();

  if (variable === 'parent') {
    const fkRe = /^#fk\s*\[\s*['"]([^'"]+)['"]\s*\]\s*\[\s*['"]([^'"]+)['"]\s*\]\s*(==|!=|>=|<=|>|<)\s*(.+)$/;
    const fm = fkRe.exec(trimmed);
    if (fm) {
      return { colKey: `fk::${fm[1]}::${fm[2]}`, op: fm[3], val: unquote(fm[4]) };
    }
    const pRe = /^#parent\s*\[\s*['"]([^'"]+)['"]\s*\]\s*(==|!=|>=|<=|>|<)\s*(.+)$/;
    const pm = pRe.exec(trimmed);
    if (pm) {
      return { colKey: `parent::${pm[1]}`, op: pm[2], val: unquote(pm[3]) };
    }
    return null;
  }

  const rRe = /^#row\s*\[\s*['"]([^'"]+)['"]\s*\]\s*(==|!=|>=|<=|>|<)\s*(.+)$/;
  const rm = rRe.exec(trimmed);
  if (rm) {
    return { colKey: `row::${rm[1]}`, op: rm[2], val: unquote(rm[3]) };
  }
  return null;
}

function unquote(raw: string): string {
  const s = raw.trim();
  if ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith('"') && s.endsWith('"'))) {
    return s.slice(1, -1);
  }
  return s;
}

function buildCondition(colKey: string, op: string, val: string): string {
  if (!colKey) return '';
  const trimmed = val.trim();
  if (!trimmed) return '';
  const isNumericOrLiteral =
    trimmed === 'null' || trimmed === 'true' || trimmed === 'false' || /^-?\d+(\.\d+)?$/.test(trimmed);
  const rhs = isNumericOrLiteral ? trimmed : `'${trimmed.replace(/'/g, "\\'")}'`;

  if (colKey.startsWith('fk::')) {
    const [, fkCol, col] = colKey.split('::');
    return `#fk['${fkCol}']['${col}'] ${op} ${rhs}`;
  }
  if (colKey.startsWith('parent::')) {
    const col = colKey.slice('parent::'.length);
    return `#parent['${col}'] ${op} ${rhs}`;
  }
  const col = colKey.startsWith('row::') ? colKey.slice('row::'.length) : colKey;
  return `#row['${col}'] ${op} ${rhs}`;
}

export function formatSpelToPlainEnglish(expr?: string): string {
  if (!expr || !expr.trim()) return 'Always (every record)';
  const p = parseSimpleCondition(expr, 'parent');
  if (p && p.colKey) {
    const opStr = p.op === '==' ? '=' : p.op;
    if (p.colKey.startsWith('fk::')) {
      const [, fkCol, col] = p.colKey.split('::');
      return `${fkCol} → ${col} ${opStr} ${p.val}`;
    }
    return `parent.${p.colKey.slice('parent::'.length)} ${opStr} ${p.val}`;
  }
  const r = parseSimpleCondition(expr, 'row');
  if (r && r.colKey) {
    const opStr = r.op === '==' ? '=' : r.op;
    return `${r.colKey.slice('row::'.length)} ${opStr} ${r.val}`;
  }
  return expr;
}

export function VisualConditionBuilder({
  variable,
  columns,
  parentSources,
  value,
  onChange,
  label = 'When condition',
  placeholderValue = 'e.g. ENTERPRISE',
  disabled = false,
}: VisualConditionBuilderProps) {
  const parsed = useMemo(() => parseSimpleCondition(value, variable), [value, variable]);
  const [advanced, setAdvanced] = useState(parsed === null && Boolean(value?.trim()));

  const selectData = useMemo(() => {
    if (variable === 'parent' && parentSources && parentSources.length > 0) {
      if (parentSources.length === 1) {
        const src = parentSources[0];
        return src.columns.map((c) => ({
          value: src.isDriving ? `parent::${c}` : `fk::${src.fkColumn}::${c}`,
          label: `${src.parentName}.${c}`,
        }));
      }
      return parentSources.map((src) => ({
        group: src.isDriving
          ? `${src.parentName} (Primary Parent via ${src.fkColumn})`
          : `${src.parentName} (via ${src.fkColumn})`,
        items: src.columns.map((c) => ({
          value: src.isDriving ? `parent::${c}` : `fk::${src.fkColumn}::${c}`,
          label: `${src.parentName}.${c}`,
        })),
      }));
    }
    const prefix = variable === 'parent' ? 'parent::' : 'row::';
    return columns.map((c) => ({ value: `${prefix}${c}`, label: c }));
  }, [variable, columns, parentSources]);

  const hasOptions =
    (variable === 'parent' && (parentSources?.some((s) => s.columns.length > 0) || columns.length > 0)) ||
    (variable === 'row' && columns.length > 0);

  const colKey = parsed?.colKey || null;
  const op = parsed?.op || '==';
  const val = parsed?.val || '';

  return (
    <div>
      <Group justify="space-between" mb={4}>
        <Text size="xs" fw={500}>
          {label}
        </Text>
        <Switch
          size="xs"
          label="Custom expression"
          disabled={disabled}
          checked={advanced}
          onChange={(e) => setAdvanced(e.currentTarget.checked)}
        />
      </Group>

      {advanced || !hasOptions ? (
        <TextInput
          size="xs"
          disabled={disabled}
          placeholder={
            variable === 'parent'
              ? "#parent['column_name'] == 'VALUE' or #fk['fk_col']['parent_col'] == 'VALUE'"
              : "#row['column_name'] == 'VALUE'"
          }
          value={value}
          onChange={(e) => onChange(e.currentTarget.value)}
        />
      ) : (
        <Group gap="xs" grow align="flex-end">
          <Select
            size="xs"
            placeholder={
              variable === 'parent'
                ? parentSources && parentSources.length > 1
                  ? 'Pick column from any parent table'
                  : 'Pick parent column'
                : 'Pick column'
            }
            clearable
            searchable
            disabled={disabled}
            data={selectData}
            value={colKey}
            onChange={(nextKey) => {
              if (!nextKey) {
                onChange('');
              } else {
                onChange(buildCondition(nextKey, op, val || 'VALUE'));
              }
            }}
          />
          <Select
            size="xs"
            disabled={disabled || !colKey}
            data={OPERATORS}
            value={op}
            onChange={(nextOp) => {
              if (colKey && nextOp) {
                onChange(buildCondition(colKey, nextOp, val));
              }
            }}
          />
          <TextInput
            size="xs"
            disabled={disabled || !colKey}
            placeholder={placeholderValue}
            value={val}
            onChange={(e) => {
              if (colKey) {
                onChange(buildCondition(colKey, op, e.currentTarget.value));
              }
            }}
          />
        </Group>
      )}
    </div>
  );
}
