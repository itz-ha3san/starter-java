"""Fixed-latency, local-only S1/S2/S4 neighbour stub for S3 session 11."""
import json
import sys
import threading
import time
import uuid
from collections import defaultdict
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from re import compile as rx
from urllib.parse import urlparse

with open(sys.argv[1] if len(sys.argv) > 1 else "s3-neighbours.json", encoding="utf-8") as handle:
    CFG = json.load(handle)
ROUTES = []
COUNTS = defaultdict(int)
LOCK = threading.Lock()

def body_value(path, request_body):
    value = request_body
    for part in path.split("."):
        if not isinstance(value, dict):
            return None
        value = value.get(part)
    return value

def fill(value, groups, request_body):
    if isinstance(value, str):
        if value.startswith("{body:") and value.endswith("}"):
            return body_value(value[6:-1], request_body)
        for index, group in enumerate(groups, 1):
            value = value.replace("{%d}" % index, group)
        return value.replace("{uuid}", str(uuid.uuid4())).replace(
            "{now}", datetime.now(timezone.utc).isoformat(timespec="milliseconds"))
    if isinstance(value, list):
        return [fill(item, groups, request_body) for item in value]
    if isinstance(value, dict):
        return {key: fill(item, groups, request_body) for key, item in value.items()}
    return value

for route in CFG["routes"]:
    route["_rx"] = rx(route["path"] + "$")

class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *_args):
        pass
    def send_json(self, status, value):
        data = json.dumps(value, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
    def handle_any(self):
        parsed = urlparse(self.path)
        if parsed.path == "/stub/stats" and self.command == "GET":
            with LOCK:
                return self.send_json(200, dict(COUNTS))
        request_body = {}
        if self.command in ("POST", "PUT", "PATCH"):
            raw = self.rfile.read(int(self.headers.get("Content-Length") or 0))
            if raw:
                try:
                    request_body = json.loads(raw.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError):
                    return self.send_json(400, {"title": "invalid JSON", "status": 400})
        for route in ROUTES:
            match = route["_rx"].match(parsed.path)
            if not match or route["method"] != self.command:
                continue
            with LOCK:
                COUNTS[f'{route["method"]} {route["path"]}'] += 1
            time.sleep(route.get("delay_ms", 0) / 1000.0)
            return self.send_json(route.get("status", 200), fill(route["body"], match.groups(), request_body))
        # Keep a bounded, credential-free record of unmatched calls so CI can
        # diagnose provider path/configuration mismatches after the request phase.
        unmatched = f"UNMATCHED {self.command} {parsed.path}"
        with LOCK:
            COUNTS[unmatched] += 1
        print(f"stub_unmatched method={self.command} path={parsed.path}", flush=True)
        return self.send_json(404, {"type":"about:blank","title":"no stub route","status":404,"code":"NOT_FOUND"})
    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = handle_any

ROUTES = CFG["routes"]
if __name__ == "__main__":
    port = int(CFG.get("port", 9000))
    print(f"S3 neighbour stub listening on :{port}; GET /stub/stats for counts", flush=True)
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()
