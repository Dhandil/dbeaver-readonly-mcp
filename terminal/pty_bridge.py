#!/usr/bin/env python3
"""One authenticated loopback WebSocket and one login shell per DBeaver view."""

import base64
import fcntl
import hashlib
import hmac
import json
import os
import pty
import re
import select
import signal
import socket
import struct
import sys
import termios
import time
from pathlib import Path

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
WEB = Path(__file__).resolve().parent / "web"
MAX_FRAME = 1 << 20
FILES = {
    "/": ("index.html", "text/html"),
    "/xterm.js": ("xterm.js", "application/javascript"),
    "/xterm.css": ("xterm.css", "text/css"),
    "/addon-fit.js": ("addon-fit.js", "application/javascript"),
    "/terminal.js": ("terminal.js", "application/javascript"),
}


def recv_exact(conn, size):
    chunks = bytearray()
    while len(chunks) < size:
        chunk = conn.recv(size - len(chunks))
        if not chunk:
            raise ConnectionError("peer closed")
        chunks.extend(chunk)
    return chunks


def read_frame(conn):
    first, second = recv_exact(conn, 2)
    opcode = first & 0x0F
    length = second & 0x7F
    if first & 0xF0 != 0x80 or not second & 0x80 or (opcode >= 8 and length > 125):
        raise ConnectionError("invalid client frame")
    if length == 126:
        length = struct.unpack("!H", recv_exact(conn, 2))[0]
    elif length == 127:
        length = struct.unpack("!Q", recv_exact(conn, 8))[0]
    if length > MAX_FRAME:
        raise ConnectionError("frame too large")
    mask = recv_exact(conn, 4)
    payload = recv_exact(conn, length)
    for index in range(length):
        payload[index] ^= mask[index % 4]
    return opcode, payload


def send_frame(conn, opcode, payload):
    size = len(payload)
    header = bytes([0x80 | opcode])
    if size < 126:
        header += bytes([size])
    else:
        header += bytes([126]) + struct.pack("!H", size)
    conn.sendall(header + payload)


def handle(conn, host, token):
    data = bytearray()
    while b"\r\n\r\n" not in data:
        chunk = conn.recv(4096)
        if not chunk or len(data) + len(chunk) > 16384:
            return False
        data.extend(chunk)
    lines = data.decode("ascii").split("\r\n")
    method, target, version = lines[0].split()
    headers = {}
    for line in lines[1:]:
        if not line:
            break
        name, value = line.split(":", 1)
        headers[name.lower()] = value.strip()
    path, _, query = target.partition("?")
    origin = "http://" + host
    if (method != "GET" or version != "HTTP/1.1" or headers.get("host") != host
            or headers.get("origin", origin) != origin
            or not hmac.compare_digest(query, "token=" + token)):
        conn.sendall(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        return False

    if path == "/ws":
        key = headers.get("sec-websocket-key", "")
        if (headers.get("origin") != origin or headers.get("upgrade", "").lower() != "websocket"
                or headers.get("sec-websocket-version") != "13"
                or len(base64.b64decode(key, validate=True)) != 16):
            conn.sendall(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            return False
        accept = base64.b64encode(hashlib.sha1((key + GUID).encode("ascii")).digest())
        conn.sendall(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                     b"Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept + b"\r\n\r\n")
        return True

    if path not in FILES:
        conn.sendall(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        return False
    filename, mime = FILES[path]
    body = (WEB / filename).read_bytes()
    if path == "/":
        body = body.replace(b"__TOKEN__", token.encode("ascii"))
    conn.sendall(("HTTP/1.1 200 OK\r\nContent-Type: %s; charset=utf-8\r\nContent-Length: %d\r\n"
                  "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n"
                  "Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                  "connect-src ws://%s; frame-ancestors 'none'; base-uri 'none'\r\n"
                  "Connection: close\r\n\r\n" % (mime, len(body), host)).encode("ascii") + body)
    return False


def accept_terminal(server, token):
    port = server.getsockname()[1]
    host = "127.0.0.1:%d" % port
    print("READY %d %s" % (port, token), flush=True)
    # WebKit can preconnect before sending requests. Only read from ready peers.
    pending = set()
    deadline = time.monotonic() + 30
    try:
        while time.monotonic() < deadline:
            readable, _, _ = select.select([0, server, *pending], [], [], 1)
            if 0 in readable:  # Java closed its end of the pipe.
                return None
            for conn in readable:
                if conn is server:
                    client, _ = server.accept()
                    if len(pending) < 16:
                        pending.add(client)
                    else:
                        client.close()
                    continue
                pending.remove(conn)
                try:
                    conn.settimeout(2)
                    if handle(conn, host, token):
                        return conn
                except (OSError, ValueError):
                    pass
                conn.close()
        raise TimeoutError("terminal did not connect")
    finally:
        for conn in pending:
            conn.close()


def resize(master, cols, rows):
    cols = max(2, min(500, int(cols)))
    rows = max(1, min(300, int(rows)))
    fcntl.ioctl(master, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))


def stop_shell(pid, master):
    try:
        foreground = os.tcgetpgrp(master)
        if foreground > 0 and foreground != pid:
            os.killpg(foreground, signal.SIGHUP)
    except OSError:
        pass
    os.close(master)
    for sig in (signal.SIGHUP, signal.SIGKILL):
        # On macOS a group containing only an exited shell can reject killpg with EPERM.
        if os.waitpid(pid, os.WNOHANG)[0]:
            return
        try:
            os.killpg(pid, sig)
        except OSError:
            try:
                os.kill(pid, sig)
            except OSError:
                pass
        for _ in range(20):
            if os.waitpid(pid, os.WNOHANG)[0]:
                return
            time.sleep(0.025)


def run_terminal(conn, cwd):
    # forkpty gives zsh a controlling TTY for job control, Ctrl+C and full-screen TUIs.
    pid, master = pty.fork()
    if pid == 0:
        try:
            os.chdir(cwd)
            os.environ.update(TERM="xterm-256color", COLORTERM="truecolor", PWD=cwd)
            os.environ.pop("PYTHONNOUSERSITE", None)
            os.execv("/bin/zsh", ["/bin/zsh", "-l"])
        finally:
            os._exit(127)
    try:
        resize(master, 80, 24)
        os.set_blocking(master, False)
        pending = bytearray()
        while True:
            readable, writable, _ = select.select([0, master, conn], [master] if pending else [], [])
            if 0 in readable:
                break
            if master in readable:
                chunk = os.read(master, 8192)
                if not chunk:
                    break
                send_frame(conn, 2, chunk)
            if master in writable:
                del pending[:os.write(master, pending)]
            if conn in readable:
                opcode, data = read_frame(conn)
                if opcode == 8:
                    break
                if opcode == 9:
                    send_frame(conn, 10, data)
                elif opcode == 2:
                    if len(pending) + len(data) > MAX_FRAME:
                        break
                    pending.extend(data)
                elif opcode == 1:
                    message = json.loads(data)
                    if isinstance(message, dict) and message.get("type") == "resize":
                        resize(master, message.get("cols", 80), message.get("rows", 24))
        send_frame(conn, 8, b"")
    except (OSError, ValueError, TypeError, OverflowError):
        pass
    finally:
        stop_shell(pid, master)


def main():
    token = sys.stdin.readline(66).strip()
    if not re.fullmatch("[0-9a-f]{64}", token):
        sys.exit(1)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as server:
        server.bind(("127.0.0.1", 0))
        server.listen(8)
        conn = accept_terminal(server, token)
    if conn is not None:
        with conn:
            run_terminal(conn, sys.argv[1])


if __name__ == "__main__":
    main()
