import { type ColumnDef, type ColumnRuleConfig, formatTableId, type TableDef } from '../../types';
import { formatSpelToPlainEnglish } from '../VisualConditionBuilder';

export interface ColumnRuleSummary {
  badge: string;
  color: string;
  detail: string;
}

/**
 * Produces a concise, monochrome-restrained badge label and detail string for a table column's
 * effective generation rule (using `indigo` strictly for FK references and `gray` elsewhere).
 */
export function summarizeColumnRule(
  col: ColumnDef,
  rule: ColumnRuleConfig,
  table: TableDef,
  fkColSet: Set<string>,
  correlatedByCol: Map<string, string>
): ColumnRuleSummary {
  if (col.systemManaged) {
    return { badge: 'DB Managed', color: 'gray', detail: 'Populated automatically by database' };
  }
  if (fkColSet.has(col.name.toUpperCase())) {
    const fk = table.foreignKeys.find((f) => f.sourceColumns.some((sc) => sc.toUpperCase() === col.name.toUpperCase()));
    return {
      badge: fk?.logical ? 'Mapped FK' : 'Foreign Key',
      color: 'indigo',
      detail: fk ? `Matches ${formatTableId(fk.targetTable)}.${fk.targetColumns.join(', ')}` : 'Parent FK',
    };
  }
  const corr = correlatedByCol.get(col.name.toUpperCase());
  if (corr && !rule.type) {
    return { badge: corr, color: 'gray', detail: 'Generated as part of correlated tuple' };
  }
  if (rule.template) {
    return { badge: 'Template', color: 'gray', detail: rule.template };
  }
  const type = rule.type ?? 'AUTO';
  switch (type) {
    case 'PATTERN':
      return { badge: 'Pattern', color: 'gray', detail: rule.mask || '#########' };
    case 'SEQUENCE':
      return { badge: 'Sequence', color: 'gray', detail: `${rule.format || '%d'} from ${rule.start ?? 1}` };
    case 'REGEX':
      return { badge: 'Regex', color: 'gray', detail: rule.regex || '' };
    case 'STRING':
      return {
        badge: 'String',
        color: 'gray',
        detail: `${rule.minLength ?? 4}–${rule.maxLength ?? col.length ?? 16} chars (${rule.charset ?? 'ALPHANUMERIC'})`,
      };
    case 'CODE_SET':
      return {
        badge: 'Code Set',
        color: 'gray',
        detail: (rule.values ?? []).map((v) => `${v.value} (${v.weight})`).join(', ') || 'No codes yet',
      };
    case 'RANGE': {
      const distTag = rule.distribution && rule.distribution !== 'UNIFORM' ? ` · ${rule.distribution}` : '';
      const bdayTag = rule.businessDaysOnly ? ' · Mon–Fri' : '';
      return {
        badge: 'Range',
        color: 'gray',
        detail:
          col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP'
            ? `${rule.startDate ?? '2020-01-01'} → ${rule.endDate ?? '2026-12-31'}${distTag}${bdayTag}`
            : `${rule.min ?? 0} .. ${rule.max ?? 1000}${distTag}`,
      };
    }
    case 'RELATIVE_DATE':
      return {
        badge: 'Relative Date',
        color: 'gray',
        detail: `+${rule.minDays ?? 1}..${rule.maxDays ?? 30}d after ${rule.afterColumn ?? '?'}${rule.businessDaysOnly ? ' · Mon–Fri' : ''}`,
      };
    case 'LEGACY_DATE':
      return {
        badge: 'Legacy Date',
        color: 'gray',
        detail: `${rule.format ?? 'yyyyMMdd'}${rule.businessDaysOnly ? ' · Mon–Fri' : ''}`,
      };
    case 'FAKER':
      return { badge: 'Faker', color: 'gray', detail: rule.provider ?? 'name.fullName' };
    case 'COMPUTED':
      return { badge: 'Formula', color: 'gray', detail: rule.expression ?? '' };
    case 'TIERED_BRACKET': {
      const count = rule.brackets?.length ?? 0;
      return {
        badge: 'Tiered Bracket',
        color: 'gray',
        detail: `${rule.inputColumn ?? '?'} · ${count} slab${count === 1 ? '' : 's'}`,
      };
    }
    case 'CONDITIONAL': {
      const branchCount = rule.cases?.length ?? (rule.when ? 1 : 0);
      return {
        badge: branchCount > 1 ? `If / Else (${branchCount})` : 'If / Else',
        color: 'gray',
        detail: rule.cases?.length
          ? `if ${formatSpelToPlainEnglish(rule.cases[0].when)}${rule.cases.length > 1 ? ` (+${rule.cases.length - 1} more)` : ''}`
          : rule.when
            ? `if ${formatSpelToPlainEnglish(rule.when)}`
            : 'Conditional rule',
      };
    }
    case 'WEIGHTED_MIX': {
      const variants = rule.variants ?? [];
      const totalW = variants.reduce((acc, v) => acc + Math.max(1, v.weight ?? 1), 0) || 1;
      return {
        badge: 'Weighted Mix',
        color: 'gray',
        detail: variants.length
          ? variants
              .map(
                (v, i) =>
                  `${Math.round((Math.max(1, v.weight ?? 1) / totalW) * 100)}% ${v.label || v.rule?.type || `Mix ${i + 1}`}`
              )
              .join(' · ')
          : 'No variants configured',
      };
    }
    case 'PAYLOAD':
      return { badge: rule.payloadFormat ?? 'JSON', color: 'gray', detail: rule.payloadTemplate ?? 'Template' };
    case 'CONSTANT':
      return { badge: 'Fixed', color: 'gray', detail: String(rule.constantValue ?? '') };
    default: {
      const ck = table.checkConstraints.find((c) => c.columnName?.toUpperCase() === col.name.toUpperCase());
      if (ck?.allowedValues?.length) {
        return {
          badge: ck.name?.startsWith('ENUM_') ? 'Auto ENUM' : 'Auto CHECK',
          color: 'gray',
          detail: ck.allowedValues.join(', '),
        };
      }
      if (ck?.comparedColumn && ck.comparisonOp) {
        return { badge: 'Auto CHECK', color: 'gray', detail: `${ck.comparisonOp} ${ck.comparedColumn}` };
      }
      if (ck && (ck.minValue != null || ck.maxValue != null)) {
        return { badge: 'Auto CHECK', color: 'gray', detail: `[${ck.minValue ?? ''}..${ck.maxValue ?? ''}]` };
      }
      return { badge: 'Auto', color: 'gray', detail: col.logicalType };
    }
  }
}
