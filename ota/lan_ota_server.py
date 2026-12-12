"""Zero-cloud local LAN OTA server for airgapped/firewalled HearthOS networks.

Security: serves ONLY allowlisted regular files (`manifest.json`, `ota-public-key.hex`,
and `*.apk`) from the top level of the configured directory — rejects symlinks (O_NOFOLLOW),
directory listings, subdirectories, and non-allowlisted files.
"""

from __future__ import annotations

import argparse
import os
import stat
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


def _is_allowed_filename(name: str) -> bool:
    if "/" in name or "\\" in name or ".." in name or not name:
        return False
    return name in ("manifest.json", "ota-public-key.hex") or name.endswith(".apk")


def create_lan_ota_server(directory: Path, host: str = "127.0.0.1", port: int = 8780) -> ThreadingHTTPServer:
    root = directory.resolve()

    class RestrictedOtaHandler(BaseHTTPRequestHandler):
        def do_GET(self):
            rel = self.path.split("?", 1)[0].lstrip("/")
            if not _is_allowed_filename(rel):
                self.send_error(403, "Forbidden: only manifest.json, ota-public-key.hex, and *.apk are served")
                return
            candidate = root / rel
            if candidate.is_symlink():
                self.send_error(403, "Forbidden: symlinks are not served")
                return
            target = candidate.resolve()
            if target.parent != root or not _is_allowed_filename(target.name):
                self.send_error(403, "Forbidden")
                return
            try:
                flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
                fd = os.open(str(candidate), flags)
                try:
                    st = os.fstat(fd)
                    if not stat.S_ISREG(st.st_mode):
                        self.send_error(403, "Forbidden: not a regular file")
                        return
                    with os.fdopen(fd, "rb") as f:
                        fd = -1
                        data = f.read()
                finally:
                    if fd >= 0:
                        os.close(fd)
            except FileNotFoundError:
                self.send_error(404, "Not found")
                return
            except OSError:
                self.send_error(403, "Forbidden")
                return

            ctype = "application/json" if rel.endswith(".json") else "application/octet-stream"
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, fmt, *args):
            pass

    return ThreadingHTTPServer((host, port), RestrictedOtaHandler)


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="Serve allowlisted HearthOS signed OTA files over LAN")
    ap.add_argument("--dir", required=True, type=Path)
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=8780)
    args = ap.parse_args(argv)
    srv = create_lan_ota_server(args.dir, args.host, args.port)
    print(f"Serving HearthOS LAN OTA from {args.dir} at http://{args.host}:{args.port}/manifest.json")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
