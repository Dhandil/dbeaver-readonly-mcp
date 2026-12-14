from pathlib import Path
import json
import os
import socket
import subprocess
import sys
import xml.etree.ElementTree as ET

project = Path(__file__).resolve().parents[1]


manifest = ET.parse(project / "plugin.xml")
commands = [node.attrib["id"] for node in manifest.findall(".//command[@id]")]
handlers = [node.attrib["commandId"] for node in manifest.findall(".//handler")]
assert len(commands) == len(set(commands)), "命令编号重复"
assert sorted(commands) == sorted(handlers), "命令和处理器注册不匹配"
assert all(node.attrib["commandId"] in commands for node in manifest.findall(".//command[@commandId]"))


assert not any(n.get("label")=="添加到上下文" for n in manifest.findall(".//menu"))
assert len(manifest.findall(".//dynamic"))==2
view_tools = subprocess.run([sys.executable,project / "bridge.py"],
    env={**os.environ,"DBEAVER_CHAT_OWNER":"test"},
    input='{"jsonrpc":"2.0","method":"tools/list","id":1}\n', text=True,
    capture_output=True,check=True,timeout=10)
assert "render_chart" in {entry["name"] for entry in json.loads(view_tools.stdout)["result"]["tools"]}


def invoke(method, request_id, **params):
    return {"jsonrpc": "2.0", "method": method, "params": params, "id": request_id}


def call(request_id, name, **arguments):
    return invoke("tools/call", request_id, name=name, arguments=arguments)


with subprocess.Popen([sys.argv[1], "-cp", sys.argv[2], "io.github.dhandil.dbeaver.mcp.Smoke"],
                      stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as java:
    try:
        assert java.stdout.readline().strip() == "READY", "Java 验证未完成"
        requests = [
            invoke("initialize", 1, protocolVersion="2025-06-18"),
            {"jsonrpc": "2.0", "method": "notifications/initialized"},
            invoke("tools/list", 2),
            call("listed", "get_database_context"),
            call("ok", "run_query", sql="SELECT 1 AS \"结果\" FROM DUAL"),
            call("delete", "run_query", sql="DELETE FROM t"),
            call("multi", "run_query", sql="SELECT 1 FROM DUAL; DELETE FROM t"),
            call("unknown", "execute_sql", sql="DELETE FROM t"),
            call("slow", "run_query", sql="SELECT SLOW FROM DUAL"),
            {"jsonrpc": "2.0", "method": "notifications/cancelled", "params": {"requestId": "slow"}},
        ]
        wire = "".join(json.dumps(request, ensure_ascii=False) + "\n" for request in requests)
        response = subprocess.run([sys.executable, project / "bridge.py"], input=wire,
                                  capture_output=True, text=True, check=True, timeout=20)
        replies = {}
        for line in response.stdout.splitlines():
            reply = json.loads(line)
            replies[reply.get("id")] = reply
        assert replies[1]["result"]["protocolVersion"] == "2025-06-18", replies[1]
        names = {tool["name"] for tool in replies[2]["result"]["tools"]}
        assert names == {"get_database_context","get_workspace_context","search_objects","get_table_info",
                         "run_query","get_query_status","cancel_query","open_sql_draft","open_table",
                         "connect_database","count_records","load_tools"}, names
        wire = json.dumps(call("load","load_tools",group="history")) + "\n" + json.dumps({"jsonrpc":"2.0","id":42,"method":"tools/list"}) + "\n"
        loaded = subprocess.run([sys.executable, project / "bridge.py"], input=wire,
                                capture_output=True, text=True, check=True, timeout=5)
        events = [json.loads(line) for line in loaded.stdout.splitlines()]
        assert any(e.get("method")=="notifications/tools/list_changed" for e in events), events
        more = next(e["result"]["tools"] for e in events if e.get("id")==42)
        assert {t["name"] for t in more} == names | {"get_call_log","list_sql_history","focus_sql_history"}
        assert json.loads(replies["listed"]["result"]["content"][0]["text"])[0]["name"] == "隔离测试", replies["listed"]
        assert json.loads(replies["ok"]["result"]["content"][0]["text"])["columns"] == ["查询"], replies["ok"]
        assert replies["delete"]["result"]["isError"] and replies["multi"]["result"]["isError"], replies
        assert replies["unknown"]["error"]["code"] == -32602, replies["unknown"]
        assert "slow" not in replies, "已取消的调用仍返回了结果"

        batch = [call(i, "run_query", sql="SELECT SLOW FROM DUAL") for i in range(8)]
        batch += [call("overflow", "search_objects"), call("control", "get_database_context")]
        wire = "".join(json.dumps(item) + "\n" for item in batch)
        response = subprocess.run([sys.executable, project / "bridge.py"], input=wire,
                                  capture_output=True, text=True, check=True, timeout=10)
        ordered = [json.loads(line) for line in response.stdout.splitlines()]
        replies = {reply["id"]: reply for reply in ordered}
        assert replies["overflow"]["error"]["code"] == -32000, replies["overflow"]
        assert ordered.index(replies["control"]) < min(ordered.index(replies[i]) for i in range(8)), ordered

        # Keep an accepted client open while the server shuts down.
        pathname = Path(os.environ["DBEAVER_READONLY_MCP_DIR"]) / "mcp.sock"
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as idle:
            idle.settimeout(2)
            idle.connect(str(pathname))
            idle.sendall(b"{")
            barrier = subprocess.run([sys.executable, project / "bridge.py"],
                                     input=json.dumps(call("barrier", "get_database_context")) + "\n",
                                     capture_output=True, text=True, check=True, timeout=5)
            assert "result" in json.loads(barrier.stdout)
            java.stdin.close()
            assert idle.recv(1) == b"", "已停止的服务仍保留客户端连接"
    finally:
        java.stdin.close()
        assert java.wait(timeout=10) == 0


socket_path = Path(os.environ["DBEAVER_READONLY_MCP_DIR"]) / "mcp.sock"
assert not socket_path.exists(), "停止后套接字仍存在"
closed = subprocess.run([sys.executable, project / "bridge.py"],
                        input=json.dumps(call("stopped", "search_objects")) + "\n",
                        capture_output=True, text=True, check=True, timeout=5)
assert json.loads(closed.stdout)["result"]["isError"]
print("通过 SQL 校验、只读事务、MCP 往返及停止测试。")


# Older installed bundles must never pass their raw result data through the new bridge.
with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as outdated:
    outdated.bind(str(socket_path))
    socket_path.chmod(0o600)
    outdated.listen(1)
    outdated.settimeout(5)
    with subprocess.Popen([sys.executable, project / "bridge.py"],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as bridge:
        bridge.stdin.write(json.dumps(call("legacy", "run_query", sql="SELECT 1 FROM DUAL")) + "\n")
        bridge.stdin.flush()
        with outdated.accept()[0] as incoming:
            incoming.settimeout(5)
            with incoming.makefile("rb") as inp:
                assert inp.readline()
                incoming.sendall(b'{"data":{"rows":[["legacy-private-value"]]}}\n')
        reply = bridge.stdout.readline()
        bridge.stdin.close()
        assert bridge.wait(timeout=5) == 0
        assert json.loads(reply)["result"]["isError"] and "legacy-private-value" not in reply
socket_path.unlink()
print("通过旧版本响应拒绝测试。")
