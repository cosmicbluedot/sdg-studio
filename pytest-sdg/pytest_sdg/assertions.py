from __future__ import annotations

import json
from typing import Any, Callable, Mapping, Sequence

from .vending import SdgSlice, lookup_table_entry


def _lookup_col(row: Mapping[str, Any], col: str) -> Any:
    if col in row:
        return row[col]
    lower = col.strip().lower()
    for k, v in row.items():
        if k.lower() == lower:
            return v
    return None


def _extract_tables(slice_data: SdgSlice | Mapping[str, Any]) -> dict[str, list[dict[str, Any]]]:
    if isinstance(slice_data, SdgSlice):
        return slice_data.tables
    return dict(slice_data.get("tables") or {})


def _extract_row_counts(slice_data: SdgSlice | Mapping[str, Any]) -> dict[str, int]:
    if isinstance(slice_data, SdgSlice):
        return slice_data.row_counts
    raw = slice_data.get("rowCounts") or slice_data.get("row_counts") or {}
    return {k: int(v) for k, v in raw.items()}


def _extract_quality_passed(slice_data: SdgSlice | Mapping[str, Any]) -> bool:
    if isinstance(slice_data, SdgSlice):
        return slice_data.quality_passed
    if "qualityPassed" in slice_data:
        return slice_data["qualityPassed"] is not False
    if "quality_passed" in slice_data:
        return slice_data["quality_passed"] is not False
    return True


def _table_rows(tables: dict[str, list[dict[str, Any]]], table_name: str) -> list[dict[str, Any]]:
    found = lookup_table_entry(tables, table_name)
    return list(found) if found is not None else []


def _table_count(
    tables: dict[str, list[dict[str, Any]]], row_counts: dict[str, int], table_name: str
) -> int:
    found = lookup_table_entry(row_counts, table_name)
    if found is not None:
        return int(found)
    return len(_table_rows(tables, table_name))


def assert_sdg_slice(
    slice_data: SdgSlice | Mapping[str, Any],
    *,
    require_quality_passed: bool = True,
    row_counts: Mapping[str, int] | None = None,
    min_rows: Mapping[str, int] | None = None,
    not_null: Mapping[str, Sequence[str]] | None = None,
    foreign_keys: Sequence[tuple[str, Sequence[str], str, Sequence[str]] | Mapping[str, Any]] | None = None,
    column_predicates: Sequence[tuple[str, str, Callable[[Any], bool]]] | None = None,
) -> None:
    """Validates quality status, row counts, non-null columns, FKs, and custom column predicates."""
    if require_quality_passed and not _extract_quality_passed(slice_data):
        raise AssertionError("SDG slice reported qualityPassed=false.")

    tables = _extract_tables(slice_data)
    counts = _extract_row_counts(slice_data)

    if row_counts:
        for table_name, expected in row_counts.items():
            actual = _table_count(tables, counts, table_name)
            if actual != expected:
                raise AssertionError(
                    f"Expected table '{table_name}' to have {expected} rows, but found {actual}."
                )

    if min_rows:
        for table_name, minimum in min_rows.items():
            actual = _table_count(tables, counts, table_name)
            if actual < minimum:
                raise AssertionError(
                    f"Expected table '{table_name}' to have >= {minimum} rows, but found {actual}."
                )

    if not_null:
        for table_name, cols in not_null.items():
            rows = _table_rows(tables, table_name)
            for idx, row in enumerate(rows):
                for col in cols:
                    if _lookup_col(row, col) is None:
                        raise AssertionError(
                            f"Null value in '{table_name}.{col}' at row {idx}."
                        )

    if foreign_keys:
        for fk in foreign_keys:
            if isinstance(fk, Mapping):
                child_table = str(fk["child_table"])
                child_cols = list(fk["child_columns"])
                parent_table = str(fk["parent_table"])
                parent_cols = list(fk["parent_columns"])
                fk_name = str(fk.get("name") or f"{child_table}->{parent_table}")
            else:
                child_table, child_cols_seq, parent_table, parent_cols_seq = fk
                child_cols = list(child_cols_seq)
                parent_cols = list(parent_cols_seq)
                fk_name = f"{child_table}->{parent_table}"

            parent_rows = _table_rows(tables, parent_table)
            child_rows = _table_rows(tables, child_table)
            parent_keys: set[str] = set()
            for prow in parent_rows:
                key_tuple = [_lookup_col(prow, c) for c in parent_cols]
                if all(v is not None for v in key_tuple):
                    parent_keys.add(json.dumps(key_tuple, sort_keys=True, default=str))

            for idx, crow in enumerate(child_rows):
                fk_tuple = [_lookup_col(crow, c) for c in child_cols]
                if any(v is None for v in fk_tuple):
                    continue
                serialized = json.dumps(fk_tuple, sort_keys=True, default=str)
                if serialized not in parent_keys:
                    raise AssertionError(
                        f"Foreign key '{fk_name}' violation at row {idx}: {serialized} missing in '{parent_table}'."
                    )

    if column_predicates:
        for table_name, col_name, predicate in column_predicates:
            rows = _table_rows(tables, table_name)
            for idx, row in enumerate(rows):
                val = _lookup_col(row, col_name)
                if not predicate(val):
                    raise AssertionError(
                        f"Predicate failed on '{table_name}.{col_name}' at row {idx} (value={val!r})."
                    )
