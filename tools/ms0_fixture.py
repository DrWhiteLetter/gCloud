#!/usr/bin/env python3
"""Serve deterministic MS0 streams on localhost only. Requires Python 3."""
import argparse
import hashlib
import re
import socket
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MIB = 1024**2
GIB = 1024 * MIB
SIZES = {
    "/small": 32 * MIB,
    "/medium": GIB,
    "/large": 4 * GIB + MIB,
    "/interrupted": 32 * MIB,
    "/stalled": 32 * MIB,
}
BLOCK = bytes(range(256)) * (MIB // 256)


def chunks(start, end):
    while start < end:
        offset = start % len(BLOCK)
        size = min(len(BLOCK) - offset, end - start)
        yield memoryview(BLOCK)[offset:offset + size]
        start += size


class FixtureHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        size = SIZES.get(self.path)
        if size is None:
            self.send_error(404)
            return
        requested = self.headers.get("Range")
        start, end = 0, size - 1
        if requested is not None:
            bounds = re.fullmatch(r"bytes=([0-9]+)-([0-9]+)", requested)
            if bounds is None:
                self.send_error(416)
                return
            start, end = map(int, bounds.groups())
            if not 0 <= start <= end < size:
                self.send_error(416)
                return

        self.send_response(206 if requested else 200)
        self.send_header("Content-Length", str(end - start + 1))
        if requested:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()

        if self.path == "/stalled":
            time.sleep(8)
            return
        cutoff = min(end + 1, start + MIB) if self.path == "/interrupted" else end + 1
        try:
            for chunk in chunks(start, cutoff):
                self.wfile.write(chunk)
            if self.path == "/interrupted":
                self.connection.shutdown(socket.SHUT_RDWR)
        except (BrokenPipeError, ConnectionResetError):
            pass


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hashes", action="store_true", help="print expected SHA-256 values")
    args = parser.parse_args()
    if args.hashes:
        for path in ("/small", "/medium", "/large", "/range"):
            start, end = (4 * GIB, 4 * GIB + 16) if path == "/range" else (0, SIZES[path])
            digest = hashlib.sha256()
            for chunk in chunks(start, end):
                digest.update(chunk)
            print(path, end - start, digest.hexdigest())
        return
    with ThreadingHTTPServer(("127.0.0.1", 8765), FixtureHandler) as server:
        server.serve_forever()


if __name__ == "__main__":
    main()
