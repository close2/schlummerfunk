#!/usr/bin/env python3
"""
A pretended second phone for trying the Schlummerfunk apps with one real phone.

    python3 tools/testphone/testphone.py

It opens a page in the browser that plays the baby phone or the parent phone. Nothing has to be installed.

Why a program and not just the page: a Schlummerfunk server accepts a browser only if the page comes from the
server itself. This program delivers the page from this computer and passes its connection on to the server,
byte for byte. Everything stays encrypted between the page and the phone, as between two phones.
"""
import argparse
import http.server
import os
import socket
import ssl
import threading
import urllib.parse
import webbrowser

PAGE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "index.html")
LOCAL = ("127.0.0.1", "localhost", "::1")
# What a WebSocket handshake needs. Origin and cookies are left out on purpose.
PASSED = ("upgrade", "connection", "sec-websocket-key", "sec-websocket-version", "sec-websocket-extensions", "sec-websocket-protocol")


def pipe(source, target):
    try:
        while True:
            data = source.recv(65536)
            if not data:
                break
            target.sendall(data)
    except OSError:
        pass
    for s in (source, target):
        try:
            s.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def answer(self, status, body, kind="text/plain; charset=utf-8"):
        data = body if isinstance(body, bytes) else body.encode()
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        url = urllib.parse.urlsplit(self.path)
        if url.path in ("/", "/index.html"):
            with open(PAGE, "rb") as f:
                self.answer(200, f.read(), "text/html; charset=utf-8")
        elif url.path == "/helper":
            self.answer(200, "schlummerfunk test phone\n")
        elif url.path == "/v1/ws":
            self.tunnel(urllib.parse.parse_qs(url.query).get("to", [""])[0])
        else:
            self.answer(404, "not found\n")

    def tunnel(self, to):
        self.close_connection = True
        # Only our own page may use this, not any web site that is open in the same browser.
        host = self.headers.get("Host", "")
        if self.headers.get("Origin", "") not in ("http://" + host, "https://" + host):
            return self.answer(403, "only for the test page\n")
        try:
            target = urllib.parse.urlsplit(to)
            secure = target.scheme == "wss"
            name, port = target.hostname, target.port or (443 if secure else 80)
        except ValueError:
            name = None
        if not name or not (secure or (target.scheme == "ws" and name in LOCAL)):
            return self.answer(400, "the server must start with wss://\n")
        try:
            upstream = socket.create_connection((name, port), timeout=15)
            if secure:
                upstream = ssl.create_default_context().wrap_socket(upstream, server_hostname=name)
            upstream.settimeout(None)
        except OSError as e:
            print(f"cannot reach {name}: {e}")
            return self.answer(502, "the server cannot be reached\n")
        lines = [f"GET {target.path.rstrip('/')}/v1/ws HTTP/1.1", f"Host: {target.netloc}"]
        lines += [f"{k}: {v}" for k, v in self.headers.items() if k.lower() in PASSED]
        try:
            upstream.sendall(("\r\n".join(lines) + "\r\n\r\n").encode())
        except OSError:
            upstream.close()
            return self.answer(502, "the server cannot be reached\n")
        print(f"connected to {name}")
        back = threading.Thread(target=pipe, args=(upstream, self.connection), daemon=True)
        back.start()
        pipe(self.connection, upstream)
        back.join()
        upstream.close()
        print(f"connection to {name} ended")


class Server(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    p = argparse.ArgumentParser(description="A pretended second phone for trying Schlummerfunk with one real phone.")
    p.add_argument("--port", type=int, default=8787)
    p.add_argument("--no-browser", action="store_true", help="do not open the page")
    args = p.parse_args()
    # Only this computer can reach it. Browsers allow microphone and encryption on http://localhost.
    server = Server(("127.0.0.1", args.port), Handler)
    address = f"http://localhost:{args.port}/"
    print(f"Schlummerfunk test phone: {address}")
    print("  as baby phone:   " + address + "#baby")
    print("  as parent phone: " + address + "#parent")
    print("Stop with Ctrl+C.")
    if not args.no_browser:
        webbrowser.open(address)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print()


if __name__ == "__main__":
    main()
