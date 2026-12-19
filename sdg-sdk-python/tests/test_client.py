from __future__ import annotations

import hashlib
import hmac
import json
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer

from sdg_client import SdgApiError, SdgClient, verify_webhook_signature


class _MockApiHandler(BaseHTTPRequestHandler):
    recorded: list[tuple[str, str, dict[str, str], str]] = []

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        return

    def _handle(self, method: str) -> None:
        length = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(length).decode("utf-8") if length > 0 else ""
        self.recorded.append((method, self.path, dict(self.headers.items()), body))

        if method == "GET" and self.path == "/api/v1/secrets/providers":
            self._send_json(200, {"envEnabled": True, "fileEnabled": True, "examples": ["env:SDG_DB_PASS"]})
            return
        if method == "POST" and self.path == "/api/v1/projects/demo/scenarios/smoke/checkout":
            self._send_json(200, {"lease": {"leaseId": "lease-7"}, "servedFromPool": True})
            return
        if method == "POST" and self.path == "/api/v1/projects/demo/leases/lease-7/release":
            self._send_json(200, {"rolledBackRows": 0})
            return
        if method == "POST" and self.path == "/api/v1/projects":
            self._send_json(
                422,
                {
                    "title": "Validation Failed",
                    "status": 422,
                    "detail": "Invalid slug",
                    "code": "validation_error",
                    "requestId": "req-py-1",
                    "fieldErrors": [{"field": "name", "message": "bad slug"}],
                },
            )
            return
        self._send_json(404, {"detail": "Not found"})

    def _send_json(self, status: int, payload: dict[str, object]) -> None:
        raw = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:  # noqa: N802
        self._handle("GET")

    def do_POST(self) -> None:  # noqa: N802
        self._handle("POST")


class SdgClientTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.server = HTTPServer(("127.0.0.1", 0), _MockApiHandler)
        cls.port = cls.server.server_port
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self) -> None:
        _MockApiHandler.recorded.clear()

    def test_secret_providers_and_lease_context_manager(self) -> None:
        client = SdgClient(f"http://127.0.0.1:{self.port}", api_key="sdg_pat_py1")
        providers = client.get_secret_providers()
        self.assertTrue(providers["envEnabled"])

        with client.lease("demo", "smoke", holder="pytest-1", idempotency_key="idem-py") as checkout:
            self.assertEqual(checkout["lease"]["leaseId"], "lease-7")

        paths = [(m, p) for m, p, _, _ in _MockApiHandler.recorded]
        self.assertEqual(
            paths,
            [
                ("GET", "/api/v1/secrets/providers"),
                ("POST", "/api/v1/projects/demo/scenarios/smoke/checkout"),
                ("POST", "/api/v1/projects/demo/leases/lease-7/release"),
            ],
        )
        checkout_headers = {k.lower(): v for k, v in _MockApiHandler.recorded[1][2].items()}
        self.assertEqual(checkout_headers.get("x-sdg-api-key"), "sdg_pat_py1")
        self.assertEqual(checkout_headers.get("idempotency-key"), "idem-py")

    def test_problem_detail_error_mapping(self) -> None:
        client = SdgClient(f"http://127.0.0.1:{self.port}")
        with self.assertRaises(SdgApiError) as ctx:
            client.create_project("bad name!")
        self.assertEqual(ctx.exception.status, 422)
        self.assertEqual(ctx.exception.code, "validation_error")
        self.assertEqual(ctx.exception.request_id, "req-py-1")
        self.assertEqual(len(ctx.exception.field_errors), 1)

    def test_webhook_hmac_verification(self) -> None:
        secret = "whsec_py_secret"
        ts = "1760000123"
        body = '{"event":"run.completed"}'
        sig = "sha256=" + hmac.new(secret.encode(), f"{ts}.{body}".encode(), hashlib.sha256).hexdigest()
        self.assertTrue(verify_webhook_signature(secret, ts, body, sig))
        self.assertFalse(verify_webhook_signature(secret, ts, body + "x", sig))
        self.assertFalse(verify_webhook_signature("other", ts, body, sig))


if __name__ == "__main__":
    unittest.main()
