import { AssertionError } from 'node:assert/strict';
function lookupMapEntry(map, tableName) {
    if (Object.hasOwn(map, tableName))
        return map[tableName];
    const lower = tableName.trim().toLowerCase();
    const bare = lower.includes('.') ? lower.slice(lower.lastIndexOf('.') + 1) : lower;
    for (const [k, v] of Object.entries(map)) {
        if (k.toLowerCase() === lower)
            return v;
    }
    for (const [k, v] of Object.entries(map)) {
        const kLower = k.toLowerCase();
        const kBare = kLower.includes('.') ? kLower.slice(kLower.lastIndexOf('.') + 1) : kLower;
        if (kBare === bare)
            return v;
    }
    return undefined;
}
function lookupColumn(row, col) {
    if (Object.hasOwn(row, col))
        return row[col];
    const lower = col.trim().toLowerCase();
    for (const [k, v] of Object.entries(row)) {
        if (k.toLowerCase() === lower)
            return v;
    }
    return undefined;
}
function getRows(slice, tableName) {
    return lookupMapEntry(slice.tables, tableName) ?? [];
}
function getRowCount(slice, tableName) {
    const fromCounts = lookupMapEntry(slice.rowCounts, tableName);
    if (fromCounts !== undefined)
        return fromCounts;
    return getRows(slice, tableName).length;
}
function fail(message, actual, expected) {
    throw new AssertionError({ message, actual, expected });
}
/**
 * Validates quality status, row counts, non-null columns, FK integrity, and custom column predicates
 * for a vended synthetic dataset slice.
 */
export function expectSdgSliceValid(slice, options = {}) {
    if (!slice || typeof slice !== 'object') {
        fail('Expected a valid SdgSliceData object.', slice, 'object');
    }
    if (options.requireQualityPassed !== false && !slice.qualityPassed) {
        fail('SDG slice reported qualityPassed=false.', slice.qualityPassed, true);
    }
    if (options.rowCounts) {
        for (const [table, expected] of Object.entries(options.rowCounts)) {
            const actual = getRowCount(slice, table);
            if (actual !== expected) {
                fail(`Expected table '${table}' to have ${expected} rows, but found ${actual}.`, actual, expected);
            }
        }
    }
    if (options.minRows) {
        for (const [table, min] of Object.entries(options.minRows)) {
            const actual = getRowCount(slice, table);
            if (actual < min) {
                fail(`Expected table '${table}' to have >= ${min} rows, but found ${actual}.`, actual, min);
            }
        }
    }
    if (options.notNull) {
        for (const [table, cols] of Object.entries(options.notNull)) {
            const rows = getRows(slice, table);
            for (let i = 0; i < rows.length; i++) {
                for (const col of cols) {
                    const val = lookupColumn(rows[i], col);
                    if (val === null || val === undefined) {
                        fail(`Null/undefined value in '${table}.${col}' at row ${i}.`, val, 'non-null');
                    }
                }
            }
        }
    }
    if (options.foreignKeys) {
        for (const fk of options.foreignKeys) {
            const parentRows = getRows(slice, fk.parentTable);
            const childRows = getRows(slice, fk.childTable);
            const parentKeys = new Set();
            for (const prow of parentRows) {
                const tuple = fk.parentColumns.map((c) => lookupColumn(prow, c));
                if (tuple.every((v) => v !== null && v !== undefined)) {
                    parentKeys.add(JSON.stringify(tuple));
                }
            }
            for (let i = 0; i < childRows.length; i++) {
                const tuple = fk.childColumns.map((c) => lookupColumn(childRows[i], c));
                if (tuple.some((v) => v === null || v === undefined))
                    continue;
                const serialized = JSON.stringify(tuple);
                if (!parentKeys.has(serialized)) {
                    fail(`Foreign key '${fk.name ?? `${fk.childTable}->${fk.parentTable}`}' violation at row ${i}: ${serialized} missing in '${fk.parentTable}'.`, serialized, fk.parentTable);
                }
            }
        }
    }
    if (options.columnPredicates) {
        for (const check of options.columnPredicates) {
            const rows = getRows(slice, check.table);
            for (let i = 0; i < rows.length; i++) {
                const val = lookupColumn(rows[i], check.column);
                if (!check.predicate(val, rows[i])) {
                    fail(check.message ??
                        `Predicate failed on '${check.table}.${check.column}' at row ${i} (value=${String(val)}).`, val, true);
                }
            }
        }
    }
}
