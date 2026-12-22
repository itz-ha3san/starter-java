"""Regression tests for the local S1/S2/S4 HTTP stub."""
import http.client
import importlib.util
import json
from pathlib import Path
import sys
import threading
from concurrent.futures import ThreadPoolExecutor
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

    def _post_risk_assessment(self, transaction_id, idempotency_key):
        body = json.dumps({"transaction_id": transaction_id})
        connection = http.client.HTTPConnection(self.host, self.port, timeout=3)
        connection.request(
            "POST",
            "/api/v1/risk-assessments",
            body=body,
            headers={
                "Content-Type": "application/json",
                "Accept": "application/json",
                "Idempotency-Key": idempotency_key,
            },
        )
        response = connection.getresponse()
        status = response.status
        payload = json.loads(response.read().decode("utf-8"))
        connection.close()
        return status, payload

    def test_repeated_idempotency_key_returns_the_identical_s4_decision(self):
        transaction_id = "11111111-2222-4333-8444-555555555556"
        key = "s4-idempotency-repeat-test"
        first_status, first_body = self._post_risk_assessment(transaction_id, key)
        second_status, second_body = self._post_risk_assessment(transaction_id, key)

        self.assertEqual(first_status, 201)
        self.assertEqual(second_status, 201)
        self.assertEqual(second_body, first_body)
        self.assertEqual(second_body["transaction_id"], transaction_id)

    def test_concurrent_duplicate_requests_share_the_first_response(self):
        transaction_id = "11111111-2222-4333-8444-555555555559"
        key = "s4-idempotency-concurrent-test"
        barrier = threading.Barrier(3)

        def submit():
            barrier.wait(timeout=2)
            return self._post_risk_assessment(transaction_id, key)

        with ThreadPoolExecutor(max_workers=2) as executor:
            first = executor.submit(submit)
            second = executor.submit(submit)
            barrier.wait(timeout=2)
            first_status, first_body = first.result(timeout=3)
            second_status, second_body = second.result(timeout=3)

        self.assertEqual(first_status, 201)
        self.assertEqual(second_status, 201)
        self.assertEqual(first_body, second_body)
        self.assertEqual(first_body["transaction_id"], transaction_id)

    def test_reusing_idempotency_key_with_a_different_body_returns_conflict(self):
        key = "s4-idempotency-conflict-test"
        first_status, _ = self._post_risk_assessment(
            "11111111-2222-4333-8444-555555555557", key
        )
        second_status, body = self._post_risk_assessment(
            "11111111-2222-4333-8444-555555555558", key
        )

        self.assertEqual(first_status, 201)
        self.assertEqual(second_status, 409)
        self.assertEqual(body["code"], "IDEMPOTENCY_KEY_REUSED")

    def test_stats_reset_starts_a_new_run_and_clears_cached_stub_decisions(self):
        transaction_id = "11111111-2222-4333-8444-555555555560"
        key = "s4-idempotency-reset-test"
        first_status, first_body = self._post_risk_assessment(transaction_id, key)
        self.assertEqual(first_status, 201)

        connection = http.client.HTTPConnection(self.host, self.port, timeout=3)
        connection.request("POST", "/stub/stats/reset")
        response = connection.getresponse()
        reset_body = json.loads(response.read().decode("utf-8"))
        connection.close()

        self.assertEqual(response.status, 200)
        self.assertEqual(reset_body["status"], "reset")

        second_status, second_body = self._post_risk_assessment(transaction_id, key)
        self.assertEqual(second_status, 201)
        self.assertNotEqual(
            second_body["decision_id"],
            first_body["decision_id"],
            "reset must clear the prior run's idempotency response cache",
        )

        connection = http.client.HTTPConnection(self.host, self.port, timeout=3)
        connection.request("GET", "/stub/stats")
        response = connection.getresponse()
        counts = json.loads(response.read().decode("utf-8"))
        connection.close()
        self.assertEqual(counts["POST /api/v1/risk-assessments"], 1)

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
            headers={"Content-Type": "application/json", "Accept": "application/json",
                     "Idempotency-Key": "chunked-risk-assessment-test"},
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

    def test_idempotency_cache_is_bounded(self):
        original_limit = stub.MAX_IDEMPOTENCY_CACHE
        stub.MAX_IDEMPOTENCY_CACHE = 2
        try:
            with stub.LOCK:
                stub.IDEMPOTENCY_RESPONSES.clear()
                stub.IDEMPOTENCY_IN_PROGRESS.clear()
            for sequence in range(4):
                status, _ = self._post_risk_assessment(
                    "11111111-2222-4333-8444-55555555555%d" % sequence,
                    "bounded-cache-test-%d" % sequence,
                )
                self.assertEqual(status, 201)
            self.assertLessEqual(len(stub.IDEMPOTENCY_RESPONSES), 2)
        finally:
            stub.MAX_IDEMPOTENCY_CACHE = original_limit
            with stub.LOCK:
                stub.IDEMPOTENCY_RESPONSES.clear()
                stub.IDEMPOTENCY_IN_PROGRESS.clear()


if __name__ == "__main__":
    unittest.main()
