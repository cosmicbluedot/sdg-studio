from __future__ import annotations

import json
import os
import shutil
import subprocess
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Sequence

from sdg_client import SdgClient


def _strip_qualifier(name: str) -> str:
    idx = name.rfind(".")
    return name[idx + 1 :] if idx >= 0 and idx + 1 < len(name) else name


def lookup_table_entry(mapping: dict[str, Any], table_name: str) -> Any:
    if table_name in mapping:
        return mapping[table_name]
    target_lower = table_name.strip().lower()
    target_bare = _strip_qualifier(target_lower)
    for k, v in mapping.items():
        if k.lower() == target_lower:
            return v
    for k, v in mapping.items():
        if _strip_qualifier(k.lower()) == target_bare:
            return v
    return None


@dataclass
class SdgSlice:
    """Immutable-style vended dataset slice returned by `vend_slice` and `sdg_slice`."""

    mode: str
    vend_id: str
    seed: int
    duration_ms: int
    format: str
    quality_passed: bool
    truncated: bool
    served_from_pool: bool
    row_counts: dict[str, int] = field(default_factory=dict)
    columns: dict[str, list[str]] = field(default_factory=dict)
    tables: dict[str, list[dict[str, Any]]] = field(default_factory=dict)
    formatted_text: str | None = None
    formatted_files: dict[str, str] | None = None
    lease_id: str | None = None
    project: str | None = None
    scenario: str | None = None
    _release_fn: Callable[[], None] | None = field(default=None, repr=False)
    _released: bool = field(default=False, repr=False)

    def table(self, table_name: str) -> list[dict[str, Any]]:
        found = lookup_table_entry(self.tables, table_name)
        return list(found) if found is not None else []

    def column_names(self, table_name: str) -> list[str]:
        found = lookup_table_entry(self.columns, table_name)
        return list(found) if found is not None else []

    def row_count(self, table_name: str) -> int:
        found = lookup_table_entry(self.row_counts, table_name)
        if found is not None:
            return int(found)
        return len(self.table(table_name))

    def release(self) -> None:
        if self._released or self._release_fn is None:
            return
        self._released = True
        self._release_fn()

    def __enter__(self) -> SdgSlice:
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.release()


def _resolve_cli_command(
    *,
    sdg_bin: str | None = None,
    sdg_cli_jar: str | None = None,
) -> list[str]:
    explicit_bin = (sdg_bin or os.environ.get("SDG_BIN") or "").strip()
    if explicit_bin:
        return [explicit_bin]
    which_sdg = shutil.which("sdg")
    if which_sdg:
        return [which_sdg]
    explicit_jar = (sdg_cli_jar or os.environ.get("SDG_CLI_JAR") or "").strip()
    candidates = [explicit_jar] if explicit_jar else [
        str(Path.cwd() / "sdg-cli" / "target" / "sdg-cli.jar"),
        str(Path(__file__).resolve().parents[2] / "sdg-cli" / "target" / "sdg-cli.jar"),
    ]
    for candidate in candidates:
        if candidate and Path(candidate).is_file():
            return ["java", "-jar", candidate]
    raise RuntimeError(
        "Unable to locate local sdg CLI binary (SDG_BIN / sdg on PATH) or sdg-cli.jar (SDG_CLI_JAR)."
    )


def _default_subprocess_runner(cmd: list[str]) -> str:
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise RuntimeError(f"sdg vend failed (exit {proc.returncode}): {proc.stderr.strip()}")
    return proc.stdout


def vend_local_slice(
    *,
    project_file: str = "sdg-project.yaml",
    rows: int = 1,
    seed: int | None = None,
    tables: Sequence[str] | None = None,
    include_children: bool = True,
    format: str = "JSON",  # noqa: A002
    project: str | None = None,
    scenario: str | None = None,
    sdg_bin: str | None = None,
    sdg_cli_jar: str | None = None,
    runner: Callable[[list[str]], str] | None = None,
) -> SdgSlice:
    """Vends a synthetic dataset slice offline via the local `sdg` CLI (`LocalSliceVendor`)."""
    fmt = (format or "JSON").strip().upper()
    args = [
        "vend",
        "-p",
        (project_file or "sdg-project.yaml").strip(),
        "--rows",
        str(max(1, int(rows))),
        "--format",
        fmt,
        "--local",
        "--json",
    ]
    if seed is not None:
        args.extend(["--seed", str(seed)])
    clean_tables = [t.strip() for t in (tables or []) if t and t.strip()]
    if clean_tables:
        args.extend(["--tables", ",".join(clean_tables)])
        if not include_children:
            args.append("--no-include-children")

    if runner is not None:
        cmd_prefix = [sdg_bin.strip()] if sdg_bin and sdg_bin.strip() else ["sdg"]
        stdout = runner(cmd_prefix + args)
    else:
        cmd_prefix = _resolve_cli_command(sdg_bin=sdg_bin, sdg_cli_jar=sdg_cli_jar)
        stdout = _default_subprocess_runner(cmd_prefix + args)

    trimmed = stdout.strip()
    if not trimmed:
        raise RuntimeError("sdg vend returned empty stdout.")
    parsed = json.loads(trimmed)
    return SdgSlice(
        mode="local",
        vend_id=str(parsed.get("vendId") or ""),
        project=project,
        scenario=scenario,
        seed=int(parsed.get("seed") if parsed.get("seed") is not None else (seed or 0)),
        duration_ms=int(parsed.get("durationMs") or 0),
        format=str(parsed.get("format") or fmt),
        quality_passed=parsed.get("qualityPassed") is not False,
        truncated=bool(parsed.get("truncated", False)),
        served_from_pool=False,
        row_counts={k: int(v) for k, v in (parsed.get("rowCounts") or {}).items()},
        columns={k: list(v) for k, v in (parsed.get("columns") or {}).items()},
        tables={k: list(v) for k, v in (parsed.get("tables") or {}).items()},
        formatted_text=parsed.get("formattedText"),
        formatted_files=parsed.get("formattedFiles"),
    )


def vend_slice(
    *,
    project: str | None = None,
    scenario: str | None = None,
    project_file: str = "sdg-project.yaml",
    rows: int = 1,
    seed: int | None = None,
    tables: Sequence[str] | None = None,
    include_children: bool = True,
    format: str = "JSON",  # noqa: A002
    server_url: str | None = None,
    api_key: str | None = None,
    ttl_seconds: int | None = None,
    burn_after_use: bool = False,
    skip_rollback: bool = False,
    idempotency_key: str | None = None,
    sdg_bin: str | None = None,
    sdg_cli_jar: str | None = None,
    client: SdgClient | None = None,
    force_local: bool = False,
    runner: Callable[[list[str]], str] | None = None,
) -> SdgSlice:
    """Dual-mode dataset vending helper (local offline CLI by default, `SdgClient` when `SDG_URL` is set)."""
    effective_url = None if force_local else (server_url or os.environ.get("SDG_URL") or "").strip() or None
    if effective_url is None and client is None:
        return vend_local_slice(
            project_file=project_file,
            rows=rows,
            seed=seed,
            tables=tables,
            include_children=include_children,
            format=format,
            project=project,
            scenario=scenario,
            sdg_bin=sdg_bin,
            sdg_cli_jar=sdg_cli_jar,
            runner=runner,
        )

    clean_project = (project or "").strip()
    if not clean_project:
        raise ValueError("vend_slice requires `project` when SDG_URL or server_url is configured.")

    effective_key = (api_key or os.environ.get("SDG_API_KEY") or "").strip() or None
    sdk_client = client or SdgClient(effective_url or "", api_key=effective_key)
    fmt = (format or "JSON").strip().upper()
    clean_scenario = (scenario or "").strip() or None

    if clean_scenario:
        body: dict[str, Any] = {"holder": "pytest-sdg", "format": fmt}
        if ttl_seconds is not None and ttl_seconds > 0:
            body["ttlSeconds"] = ttl_seconds
        resp = sdk_client.checkout(
            clean_project, clean_scenario, body, idempotency_key=idempotency_key
        )
        lease = resp.get("lease") or {}
        lease_id = str(lease.get("leaseId") or "")
        resp_tables = {k: list(v) for k, v in (resp.get("tables") or {}).items()}
        raw_counts = lease.get("rowCounts")
        row_counts = (
            {k: int(v) for k, v in raw_counts.items()}
            if isinstance(raw_counts, dict)
            else {k: len(v) for k, v in resp_tables.items()}
        )

        def _release() -> None:
            if lease_id:
                sdk_client.release_lease(
                    clean_project,
                    lease_id,
                    {"burn": bool(burn_after_use), "skipRollback": bool(skip_rollback)},
                )

        return SdgSlice(
            mode="http",
            vend_id=lease_id,
            lease_id=lease_id,
            project=clean_project,
            scenario=clean_scenario,
            seed=int(lease.get("seed") or 0),
            duration_ms=0,
            format=str(resp.get("format") or fmt),
            quality_passed=resp.get("qualityPassed") is not False,
            truncated=bool(resp.get("truncated", False)),
            served_from_pool=bool(resp.get("servedFromPool", False)),
            row_counts=row_counts,
            columns={k: list(v) for k, v in (resp.get("columns") or {}).items()},
            tables=resp_tables,
            formatted_text=resp.get("formattedText"),
            formatted_files=resp.get("formattedFiles"),
            _release_fn=_release,
        )

    vend_payload: dict[str, Any] = {"rowsPerTable": max(1, int(rows)), "format": fmt}
    if seed is not None:
        vend_payload["seed"] = seed
    clean_tables = [t.strip() for t in (tables or []) if t and t.strip()]
    if clean_tables:
        vend_payload["subsetTables"] = clean_tables
        vend_payload["includeChildTables"] = bool(include_children)

    resp = sdk_client.vend(clean_project, vend_payload, idempotency_key=idempotency_key)
    return SdgSlice(
        mode="http",
        vend_id=str(resp.get("vendId") or ""),
        project=clean_project,
        seed=int(resp.get("seed") or 0),
        duration_ms=int(resp.get("durationMs") or 0),
        format=str(resp.get("format") or fmt),
        quality_passed=resp.get("qualityPassed") is not False,
        truncated=bool(resp.get("truncated", False)),
        served_from_pool=False,
        row_counts={k: int(v) for k, v in (resp.get("rowCounts") or {}).items()},
        columns={k: list(v) for k, v in (resp.get("columns") or {}).items()},
        tables={k: list(v) for k, v in (resp.get("tables") or {}).items()},
        formatted_text=resp.get("formattedText"),
        formatted_files=resp.get("formattedFiles"),
    )
