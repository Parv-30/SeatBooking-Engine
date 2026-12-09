"""Webhook sink of the provider failure tests.

Verifies X-Ledger-Signature (t=<unix>,v1=<hex HMAC-SHA256(secret, t + "." + body)>, one v1 per listed
secret) and appends every delivery to a file, so a delivery survives a restart of the sink.

  POST /hook      200 if the signature is valid, 400 if not (both are recorded, with verified true/false)
  GET  /received  every recorded delivery as a JSON array
  POST /reset     forgets everything
  GET  /healthz

Test double only: it keeps no secret anywhere but its environment and logs no body.
"""
import hashlib
import hmac
import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SECRETS = [s.strip() for s in os.environ.get("SINK_SECRETS", "").split(",") if s.strip()]
FILE = os.environ.get("SINK_FILE", "/data/received.jsonl")
LOCK = threading.Lock()


def verify(header, body):
    t, candidates = None, []
    for part in (header or "").split(","):
        key, _, value = part.strip().partition("=")
        if key == "t":
            t = value
        elif key == "v1":
            candidates.append(value)
    if not t or not candidates:
        return False
    for secret in SECRETS:
        mac = hmac.new(secret.encode(), t.encode() + b"." + body, hashlib.sha256).hexdigest()
        if any(hmac.compare_digest(mac, c) for c in candidates):
            return True
    return False


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # no access log: it would carry nothing useful and bodies stay out
        pass

    def _send(self, code, payload=b"", ctype="application/json"):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self):
        if self.path == "/healthz":
            return self._send(200, b"ok", "text/plain")
        if self.path == "/received":
            with LOCK:
                lines = open(FILE).read().splitlines() if os.path.exists(FILE) else []
            return self._send(200, ("[" + ",".join(lines) + "]").encode())
        return self._send(404, b"{}")

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length)
        if self.path == "/reset":
            with LOCK:
                open(FILE, "w").close()
            return self._send(200, b"{}")
        if self.path != "/hook":
            return self._send(404, b"{}")
        verified = verify(self.headers.get("X-Ledger-Signature"), body)
        record = {"verified": verified, "receivedAt": time.time()}
        try:
            event = json.loads(body)
            record.update(id=event.get("id"), type=event.get("type"),
                          objectId=(event.get("data") or {}).get("objectId"),
                          status=(event.get("data") or {}).get("status"))
        except ValueError:
            record["verified"] = False
        with LOCK:
            with open(FILE, "a") as f:
                f.write(json.dumps(record) + "\n")
                f.flush()
                os.fsync(f.fileno())
        return self._send(200 if record["verified"] else 400, b"{}")


if __name__ == "__main__":
    if not SECRETS:
        raise SystemExit("SINK_SECRETS is empty")
    os.makedirs(os.path.dirname(FILE), exist_ok=True)
    ThreadingHTTPServer(("0.0.0.0", 8080), Handler).serve_forever()
