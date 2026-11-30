#!/usr/bin/env python3
"""Local Maven mirror for flaky upstream 404s.

Serves http://127.0.0.1:8081/maven2/<path> from repo.maven.apache.org, retrying a
404/5xx up to RETRIES times (the upstream path through the egress proxy sometimes
answers 404 for files that exist). Successful files are cached on disk.
"""
import http.server
import os
import socketserver
import sys
import time
import urllib.error
import urllib.request

UPSTREAMS = ["https://repo.maven.apache.org/maven2", "https://repo1.maven.org/maven2"]
CACHE = os.environ.get("M2_MIRROR_CACHE", os.path.expanduser("~/.cache/maven-retry-mirror"))
RETRIES = 20
NEG = set()


def fetch(path):
    last = 404
    for attempt in range(RETRIES):
        for up in UPSTREAMS:
            try:
                with urllib.request.urlopen(up + path, timeout=30) as r:
                    return 200, r.read()
            except urllib.error.HTTPError as e:
                last = e.code
            except Exception:
                last = 502
        time.sleep(0.1)
    return last, b""


class H(http.server.BaseHTTPRequestHandler):
    def _serve(self, body_wanted):
        if not self.path.startswith("/maven2/"):
            self.send_error(404)
            return
        path = self.path[len("/maven2"):].split("?")[0]
        local = os.path.join(CACHE, path.lstrip("/"))
        if os.path.isfile(local):
            data, code = open(local, "rb").read(), 200
        elif path in NEG:
            code, data = 404, b""
        else:
            code, data = fetch(path)
            if code == 404:
                NEG.add(path)
            if code == 200:
                os.makedirs(os.path.dirname(local), exist_ok=True)
                with open(local + ".part", "wb") as f:
                    f.write(data)
                os.replace(local + ".part", local)
        if code != 200:
            self.send_error(code)
            return
        self.send_response(200)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if body_wanted:
            self.wfile.write(data)

    def do_GET(self):
        self._serve(True)

    def do_HEAD(self):
        self._serve(False)

    def log_message(self, fmt, *args):
        if args and str(args[1]) != "200":
            sys.stderr.write("%s %s\n" % (args[1], self.path))


class S(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True


if __name__ == "__main__":
    S(("127.0.0.1", 8081), H).serve_forever()
