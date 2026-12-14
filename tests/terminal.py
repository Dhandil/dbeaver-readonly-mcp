#!/usr/bin/env python3
"""Verify the PTY bridge without a browser: HTTP assets, WebSocket handshake, shell and PATH."""

import base64
import hashlib
import json
import os
import socket
import struct
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path
from urllib.parse import urlsplit


def recv_exact(sock, size):
    data = b""
    while len(data) < size:
        chunk = sock.recv(size - len(data))
        if not chunk:
            raise ConnectionError("closed")
        data += chunk
    return data


def read_frame(sock):
    first, second = recv_exact(sock, 2)
    opcode = first & 0x0F
    length = second & 0x7F
    if length == 126:
        length = struct.unpack("!H", recv_exact(sock, 2))[0]
    elif length == 127:
        length = struct.unpack("!Q", recv_exact(sock, 8))[0]
    return opcode, recv_exact(sock, length)


def client_frame(payload, opcode):
    mask = os.urandom(4)
    size = len(payload)
    header = bytes([0x80 | opcode])
    if size < 126:
        header += bytes([0x80 | size])
    elif size < 65536:
        header += bytes([0x80 | 126]) + struct.pack("!H", size)
    else:
        header += bytes([0x80 | 127]) + struct.pack("!Q", size)
    body = bytes(byte ^ mask[index % 4] for index, byte in enumerate(payload))
    return header + mask + body


def handshake(port, token, origin=None):
    sock = socket.create_connection(("127.0.0.1", port), timeout=10)
    key = base64.b64encode(os.urandom(16)).decode()
    origin = origin or "http://127.0.0.1:%d" % port
    request = ("GET /ws?token=" + token + " HTTP/1.1\r\n"
               "Host: 127.0.0.1:" + str(port) + "\r\n"
               "Origin: " + origin + "\r\n"
               "Upgrade: websocket\r\nConnection: Upgrade\r\n"
               "Sec-WebSocket-Key: " + key + "\r\n"
               "Sec-WebSocket-Version: 13\r\n\r\n")
    sock.sendall(request.encode())
    head = b""
    while b"\r\n\r\n" not in head:
        chunk = sock.recv(1)
        if not chunk:
            raise ConnectionError("handshake closed")
        head += chunk
    if b"101 Switching Protocols" in head:
        accept = hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()
        assert base64.b64encode(accept) in head
    return sock, head.decode("latin-1")


def collect(sock, seconds, idle=0.8):
    """Read PTY output until the stream goes quiet, so command echo cannot end it early."""
    deadline = time.time() + seconds
    buffer = b""
    last = time.time()
    while time.time() < deadline:
        sock.settimeout(0.2)
        try:
            opcode, payload = read_frame(sock)
        except socket.timeout:
            if buffer and time.time() - last > idle:
                break
            continue
        except ConnectionError:
            break
        if opcode == 0x2:
            buffer += payload
            last = time.time()
        elif opcode == 0x8:
            break
    return buffer


def command(sock, line):
    sock.sendall(client_frame((line + "\n").encode(), 2))
    return collect(sock, 6, 0.4)


def test_terminal(exit_shell):
    java, classpath = sys.argv[1:]
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory).resolve()
        env = dict(os.environ, ZDOTDIR=str(root), HISTFILE="/dev/null", DBEAVER_READONLY_MCP_DIR=str(root))
        bridge = subprocess.Popen(
            [java, "-Djava.io.tmpdir=" + str(root), "-cp", classpath,
             "io.github.dhandil.dbeaver.mcp.TerminalSmoke", str(root)],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, env=env)
        try:
            url = urlsplit(bridge.stdout.readline().strip())
            assert url.hostname == "127.0.0.1" and url.port, "终端桥未启动"
            token = url.query.split("=")[1]
            assert len(token) == 64
            folder, = root.glob("dbeaver-terminal-*")
            assert folder.stat().st_mode & 0o777 == 0o700
            if exit_shell:
                sock, head = handshake(url.port, token)
                with sock:
                    assert "101" in head
                    collect(sock, 5, 0.4)
                    sock.sendall(client_frame(b"exit\n", 2))
                    assert bridge.wait(timeout=6) == 0 and not folder.exists()
                print("zsh 主动退出后终端桥回收通过")
                return
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
            base = "http://" + url.netloc
            for asset, marker in [("/", "Codex"), ("/xterm.js", "Terminal"), ("/xterm.css", ".xterm"),
                                  ("/addon-fit.js", "FitAddon"), ("/terminal.js", "WebSocket")]:
                with opener.open(base + asset + "?" + url.query, timeout=5) as response:
                    data = response.read().decode()
                    assert marker in data and "__TOKEN__" not in data
                    assert response.headers["Referrer-Policy"] == "no-referrer"
            for path in ("/", "/?token=wrong", "/terminal.js", "/../pty_bridge.py?" + url.query):
                try:
                    opener.open(base + path, timeout=5)
                    raise AssertionError("未拒绝非法请求")
                except urllib.error.HTTPError as error:
                    assert error.code in (403, 404)
            for secret, origin in [("wrong", None), (token, "https://example.invalid")]:
                sock, head = handshake(url.port, secret, origin)
                sock.close()
                assert "403" in head
            print("终端资源、目录权限、令牌及来源校验通过")
            sock, head = handshake(url.port, token)
            with sock:
                assert "101" in head
                collect(sock, 5, 0.5)
                sock.sendall(client_frame(json.dumps({"type": "resize", "cols": 100, "rows": 30}).encode(), 1))
                assert b"30 100" in command(sock, "stty size"), "终端尺寸不匹配"
                assert b"PTY_OK" in command(sock, "printf 'PTY_%s\\n' OK"), "回显失败"
                assert str(root).encode() in command(sock, "pwd"), "工作目录不匹配"
                assert b"/dev/tty" in command(sock, "tty"), "未分配 PTY"
                assert b"LOGIN_OK" in command(sock, "[[ -o login && -t 0 ]] && printf 'LOGIN_%s' OK")
                if Path("/opt/homebrew/bin/codex").exists():
                    assert b"/codex" in command(sock, "command -v codex"), "登录 shell 未找到 codex"
                print("登录 shell、PATH、工作目录、真 PTY 和窗口缩放通过")
                bridge.stdin.close()
                assert bridge.wait(timeout=6) == 0 and not folder.exists()
                assert sock.recv(2) in (b"", b"\x88\x00")
                print("视图关闭、子进程回收和临时目录清理通过")
        finally:
            if bridge.poll() is None:
                bridge.stdin.close()
                try:
                    bridge.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    bridge.kill()
                    bridge.wait()


if __name__ == "__main__":
    test_terminal(False)
    test_terminal(True)
