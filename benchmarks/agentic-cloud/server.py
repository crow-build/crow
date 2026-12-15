"""HTTP control for hosts reached only over HTTP (Cloudflare Containers, behind a Worker).

POST /run?label=L&sustain=S  starts bench.sh in the background (one run at a time)
POST /cold?label=L           runs cold.sh and returns its JSON lines when done
GET  /status                 {"running": bool, "label": ...}
GET  /results?label=L        the run's JSON lines so far
GET  /health                 200 once the server is up (the container is ready)"""

import http.server
import json
import os
import subprocess
import threading
import urllib.parse

P0 = os.environ.get("CROW_P0", "/opt/p0")
RESULTS = os.environ.get("RESULTS", "/work/results")
state = {"proc": None, "label": None}
lock = threading.Lock()


class Handler(http.server.BaseHTTPRequestHandler):
    def _send(self, code, body, ctype="application/json"):
        data = body.encode() if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("content-type", ctype)
        self.send_header("content-length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _query(self):
        parsed = urllib.parse.urlparse(self.path)
        return parsed.path, {k: v[0] for k, v in urllib.parse.parse_qs(parsed.query).items()}

    def do_GET(self):
        path, q = self._query()
        if path == "/health":
            return self._send(200, "{\"ok\":true}")
        if path == "/status":
            with lock:
                p = state["proc"]
                running = p is not None and p.poll() is None
                return self._send(200, json.dumps({"running": running, "label": state["label"]}))
        if path == "/results":
            label = os.path.basename(q.get("label", ""))
            try:
                with open(os.path.join(RESULTS, label + ".jsonl"), "rb") as f:
                    return self._send(200, f.read(), "application/x-ndjson")
            except OSError:
                return self._send(404, "{\"error\":\"no results\"}")
        self._send(404, "{}")

    def do_POST(self):
        path, q = self._query()
        label = os.path.basename(q.get("label", "cf"))
        if path == "/run":
            with lock:
                if state["proc"] is not None and state["proc"].poll() is None:
                    return self._send(409, "{\"error\":\"already running\"}")
                state["proc"] = subprocess.Popen(
                    [P0 + "/bench.sh", label, q.get("sustain", "0")],
                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                state["label"] = label
            return self._send(202, json.dumps({"started": label}))
        if path == "/cold":
            out = subprocess.run([P0 + "/cold.sh", label], capture_output=True)
            return self._send(200, out.stdout, "application/x-ndjson")
        self._send(404, "{}")

    def log_message(self, *args):
        pass


http.server.ThreadingHTTPServer(("0.0.0.0", 8080), Handler).serve_forever()
