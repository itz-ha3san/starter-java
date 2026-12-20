"""Regression tests for the local S1/S2/S4 HTTP stub."""
import http.client
import importlib.util
import json
from pathlib import Path
import sys
import threading
import unittest
from http.server import ThreadingHTTPServer

STUB_PATH = Path(__file__).with_name("perf_stub.py")
CONFIG_PATH = Path(__file__).with_name("s3-neighbours.json")
_original_argv = sys.argv[:]
sys.argv = [str(STUB_PATH), str(CONFIG_PATH)]
try:
    spec = importlib.util.spec_from_file_location("session11_perf_stub", STUB_PATH)
    stub = importlib.util.module_from_spec(spec)
    assert spec and spec.loader
    spec.loader.exec_module(stub)
finally:
    sys.argv = _original_argv


class ChunkedRequestBodyTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), stub.Handler)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.host, cls.port = cls.server.server_address

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join(timeout=2)

    def test_chunked_risk_assessment_body_is_consumed_and_echoed(self):
        transaction_id = "11111111-2222-4333-8444-555555555555"
        chunks = iter([
            b'{"transaction_id":',
            b'"11111111-2222-4333-',
            b'8444-555555555555"}',
        ])
        connection = http.client.HTTPConnection(self.host, self.port, timeout=3)
        connection.request(
            "POST",
            "/api/v1/risk-assessments",
            body=chunks,
            headers={"Content-Type": "application/json", "Accept": "application/json"},
        )
        response = connection.getresponse()
        payload = json.loads(response.read().decode("utf-8"))

        self.assertEqual(response.status, 201)
        self.assertEqual(response.getheader("Content-Type"), "application/json")
        self.assertEqual(response.getheader("Connection"), "close")
        self.assertEqual(payload["transaction_id"], transaction_id)
        self.assertGreaterEqual(stub.COUNTS["REQUEST_BODY_CHUNKED"], 1)
        self.assertIsNone(connection.sock, "the stub must close the HTTP/1.1 connection")
        connection.close()


if __name__ == "__main__":
    unittest.main()
