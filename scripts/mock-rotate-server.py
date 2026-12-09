#!/usr/bin/env python3
"""Mock of the "change IP" link for tests (scripts/test-all.sh).

    python3 scripts/mock-rotate-server.py            # listens on 127.0.0.1:8099
    adb reverse tcp:8099 tcp:8099                    # the phone sees it as 127.0.0.1:8099

  GET /rotate...      -> 200 {"status":"ok"}
  GET /fail?key=TOKEN -> 500, body contains TOKEN (we check that the app cuts it out)

It writes only the path without ?query to its own log - the token is not printed.
"""
import http.server
import sys
from urllib.parse import parse_qs, urlsplit


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        u = urlsplit(self.path)
        sys.stderr.write("HIT %s\n" % u.path)
        sys.stderr.flush()
        if u.path.startswith("/rotate"):
            code, body = 200, b'{"status":"ok"}'
        else:
            token = parse_qs(u.query).get("key", [""])[0]
            body = ("error: token %s is expired, contact support" % token).encode()
            code = 500
        self.send_response(code)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass  # the standard log prints the whole path together with the token


http.server.HTTPServer(("127.0.0.1", 8099), Handler).serve_forever()
