from __future__ import annotations

import json
import os
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from unittest import mock

from pytest_sdg import SdgSlice, assert_sdg_slice, vend_local_slice, vend_slice
from pytest_sdg.plugin import SdgSession, _vend_from_marker, pytest_configure
from pytest_sdg.vending import _resolve_cli_command


class _MockVendHandler(BaseHTTPRequestHandler):
    calls: list[tuple[str, str, dict[str, str], str]] = []

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        return

    def do_POST(self) -> None:  # noqa: N802
        length = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(length).decode("utf-8") if length > 0 else ""
        self.calls.append(("POST", self.path, dict(self.headers.items()), body))

        if self.path.endswith("/checkout"):
            payload = {
                "lease": {
                    "leaseId": "lease-py-1",
                    "seed": 321,
                    "rowCounts": {"public.customers": 1},
                },
                "servedFromPool": True,
                "format": "JSON",
                "qualityPassed": True,
                "columns": {"public.customers": ["id", "tier"]},
                "tables": {"public.customers": [{"id": 1, "tier": "GOLD"}]},
            }
        elif self.path.endswith("/release"):
            payload = {"leaseId": "lease-py-1", "rolledBackRows": 0}
        elif self.path.endswith("/vend"):
            payload = {
                "vendId": "vend-py-1",
                "seed": 42,
                "durationMs": 5,
                "format": "SQL",
                "qualityPassed": True,
                "truncated": False,
                "rowCounts": {"customers": 2},
                "columns": {"customers": ["id"]},
                "tables": {"customers": [{"id": 1}, {"id": 2}]},
                "formattedText": "INSERT INTO customers VALUES (1);",
            }
        else:
            self.send_response(404)
            self.end_headers()
            return

        raw = json.dumps(payload).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


class PytestSdgTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.server = HTTPServer(("127.0.0.1", 0), _MockVendHandler)
        cls.port = cls.server.server_port
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self) -> None:
        _MockVendHandler.calls.clear()

    def _base_url(self) -> str:
        return f"http://127.0.0.1:{self.port}"

    def test_vend_local_slice_flags_and_jar_resolution(self) -> None:
        recorded_cmds: list[list[str]] = []

        def fake_runner(cmd: list[str]) -> str:
            recorded_cmds.append(cmd)
            return json.dumps(
                {
                    "vendId": "local-py-1",
                    "seed": 2026,
                    "durationMs": 7,
                    "format": "SQL",
                    "qualityPassed": True,
                    "truncated": False,
                    "rowCounts": {"customers": 3},
                    "columns": {"customers": ["id", "tier"]},
                    "tables": {"customers": [{"id": 1, "tier": "GOLD"}]},
                    "formattedText": "INSERT INTO customers VALUES (1, 'GOLD');",
                }
            )

        sliced = vend_local_slice(
            project_file="demo/sdg-project.yaml",
            rows=3,
            seed=2026,
            tables=["customers", "orders"],
            include_children=False,
            format="SQL",
            sdg_bin="/usr/local/bin/sdg",
            runner=fake_runner,
        )
        self.assertEqual(
            recorded_cmds[0],
            [
                "/usr/local/bin/sdg",
                "vend",
                "-p",
                "demo/sdg-project.yaml",
                "--rows",
                "3",
                "--format",
                "SQL",
                "--local",
                "--json",
                "--seed",
                "2026",
                "--tables",
                "customers,orders",
                "--no-include-children",
            ],
        )
        self.assertEqual(sliced.mode, "local")
        self.assertEqual(sliced.row_count("customers"), 3)
        self.assertEqual(sliced.table("CUSTOMERS")[0]["tier"], "GOLD")
        self.assertEqual(sliced.column_names("customers"), ["id", "tier"])

        with self.assertRaises(RuntimeError):
            vend_local_slice(runner=lambda _cmd: "   ")

        with tempfile.NamedTemporaryFile(suffix=".jar") as tmp_jar:
            with mock.patch("shutil.which", return_value=None):
                with mock.patch.dict(os.environ, {"SDG_BIN": "", "SDG_CLI_JAR": tmp_jar.name}, clear=False):
                    self.assertEqual(_resolve_cli_command(), ["java", "-jar", tmp_jar.name])

    def test_vend_slice_http_checkout_release_and_stateless_vend(self) -> None:
        with vend_slice(
            project="shop",
            scenario="vip",
            server_url=self._base_url(),
            api_key="sdg_pat_py",
            ttl_seconds=120,
            burn_after_use=True,
            skip_rollback=True,
        ) as leased:
            self.assertEqual(leased.mode, "http")
            self.assertEqual(leased.lease_id, "lease-py-1")
            self.assertTrue(leased.served_from_pool)
            self.assertEqual(leased.row_count("customers"), 1)
        leased.release()  # idempotent second call

        self.assertEqual(len(_MockVendHandler.calls), 2)
        self.assertEqual(_MockVendHandler.calls[0][1], "/api/v1/projects/shop/scenarios/vip/checkout")
        self.assertEqual(_MockVendHandler.calls[1][1], "/api/v1/projects/shop/leases/lease-py-1/release")
        self.assertEqual(json.loads(_MockVendHandler.calls[1][3]), {"burn": True, "skipRollback": True})

        vended = vend_slice(
            project="shop",
            rows=2,
            seed=42,
            tables=["customers"],
            include_children=False,
            format="SQL",
            server_url=self._base_url(),
        )
        self.assertEqual(vended.vend_id, "vend-py-1")
        self.assertEqual(vended.formatted_text, "INSERT INTO customers VALUES (1);")

        with self.assertRaises(ValueError):
            vend_slice(server_url=self._base_url())

        forced_local = vend_slice(
            server_url=self._base_url(),
            force_local=True,
            runner=lambda _c: json.dumps({"vendId": "local-forced", "seed": 1, "qualityPassed": True}),
        )
        self.assertEqual(forced_local.mode, "local")

    def test_assert_sdg_slice_pass_and_fail_paths(self) -> None:
        sliced = SdgSlice(
            mode="local",
            vend_id="local-1",
            seed=1,
            duration_ms=2,
            format="JSON",
            quality_passed=True,
            truncated=False,
            served_from_pool=False,
            row_counts={"public.customers": 2, "public.orders": 2},
            columns={"public.customers": ["id", "tier"]},
            tables={
                "public.customers": [{"id": 1, "tier": "GOLD"}, {"id": 2, "tier": "SILVER"}],
                "public.orders": [{"id": 10, "customer_id": 1, "amount": 50}, {"id": 11, "customer_id": None, "amount": 25}],
            },
        )

        assert_sdg_slice(
            sliced,
            row_counts={"customers": 2, "ORDERS": 2},
            min_rows={"customers": 1},
            not_null={"customers": ["id", "tier"]},
            foreign_keys=[("orders", ["customer_id"], "customers", ["id"])],
            column_predicates=[("orders", "amount", lambda v: isinstance(v, int) and v > 0)],
        )

        # Raw dict payload support
        assert_sdg_slice(
            {"qualityPassed": True, "tables": {"users": [{"id": 1}]}, "rowCounts": {"users": 1}},
            row_counts={"users": 1},
        )

        with self.assertRaises(AssertionError):
            assert_sdg_slice({"qualityPassed": False, "tables": {}})
        with self.assertRaises(AssertionError):
            assert_sdg_slice(sliced, row_counts={"customers": 5})
        with self.assertRaises(AssertionError):
            assert_sdg_slice(sliced, min_rows={"customers": 5})
        with self.assertRaises(AssertionError):
            assert_sdg_slice(sliced, not_null={"orders": ["customer_id"]})
        with self.assertRaises(AssertionError):
            assert_sdg_slice(
                {
                    "qualityPassed": True,
                    "tables": {
                        "customers": [{"id": 1}],
                        "orders": [{"id": 10, "customer_id": 999}],
                    },
                },
                foreign_keys=[{"child_table": "orders", "child_columns": ["customer_id"], "parent_table": "customers", "parent_columns": ["id"]}],
            )
        with self.assertRaises(AssertionError):
            assert_sdg_slice(sliced, column_predicates=[("orders", "amount", lambda v: int(v) > 100)])

    def test_plugin_marker_and_session_lifecycle(self) -> None:
        recorded_lines: list[tuple[str, str]] = []

        class FakeConfig:
            def addinivalue_line(self, name: str, line: str) -> None:
                recorded_lines.append((name, line))

        pytest_configure(FakeConfig())
        self.assertEqual(len(recorded_lines), 1)
        self.assertEqual(recorded_lines[0][0], "markers")
        self.assertIn("sdg(", recorded_lines[0][1])

        session = SdgSession()
        s = session.vend(project="shop", scenario="vip", server_url=self._base_url())
        session.assert_valid(s, row_counts={"customers": 1})
        session.release_all()
        self.assertEqual(_MockVendHandler.calls[-1][1], "/api/v1/projects/shop/leases/lease-py-1/release")

        class FakeMarker:
            kwargs = {"project": "shop", "server_url": self._base_url(), "rows": 2}

        marked = _vend_from_marker(FakeMarker())
        self.assertEqual(marked.vend_id, "vend-py-1")


if __name__ == "__main__":
    unittest.main()
