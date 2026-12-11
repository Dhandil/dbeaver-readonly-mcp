#!/usr/bin/env python3
"""Codex starts this process; database access stays inside DBeaver."""

import json
import os
from pathlib import Path
import socket
import stat
import sys
import threading

MAX_REQUEST_BYTES = 80_000
MAX_REPLY_BYTES = 230_000
ROW_LIMIT = {"type": "integer", "minimum": 1, "maximum": 200, "default": 50}
OBJECT_NAME = {"type": "string", "minLength": 1, "maxLength": 128}
RESULT_ID = {"type": "string", "minLength": 1, "maxLength": 80}
PROTOCOLS = ("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")


def tool(name, description, properties, required=(), *, read_only=True):
    return {
        "name": name,
        "description": description,
        "inputSchema": {
            "type": "object", "properties": properties,
            "required": list(required), "additionalProperties": False,
        },
        "annotations": {"readOnlyHint": read_only, "destructiveHint": False, "openWorldHint": False},
    }


TOOLS = [
    tool("list_connections", "查看 DBeaver 里提前授权的达梦连接和连接状态。", {}),
    tool("connect_database", "按需打开提前授权的达梦连接，或复用现有连接。", {}, read_only=False),
    tool("get_service_status", "查看只读 MCP 和已授权数据库连接的运行状态。", {}),
    tool("get_call_log", "查看最近的工具调用时间、耗时和状态。", {}),
    tool("get_active_editor", "查看当前已授权的 SQL 标签页状态，不读取编辑器文本。", {}),
    tool("get_active_result", "查看当前已加载结果的行列数和用户通过 DBeaver 明确共享的单元格。", {}),
    tool("get_last_sql_error", "查看当前服务会话中已授权连接最近一次手动 SQL 的错误摘要。", {}),
    tool("open_sql_draft", "把只读 SQL 放入新的 DBeaver 草稿，不执行。",
         {"sql": {"type": "string", "minLength": 1, "maxLength": 16000}}, ("sql",), read_only=False),
    tool("list_schemas", "列出当前账号可见的达梦模式。", {"max_rows": ROW_LIMIT}),
    tool("list_tables", "列出指定模式的表和视图。模式名称区分大小写。",
         {"schema": OBJECT_NAME, "max_rows": ROW_LIMIT}, ("schema",)),
    tool("describe_table", "查看指定表或视图的列、类型和可空属性。名称区分大小写。",
         {"schema": OBJECT_NAME, "table": OBJECT_NAME, "max_rows": ROW_LIMIT}, ("schema", "table")),
    tool("run_query", "在达梦只读事务中执行一条 SELECT 或 WITH…SELECT。MCP 返回行列摘要，完整预览留在 DBeaver。",
         {"sql": {"type": "string", "minLength": 1, "maxLength": 16000}, "max_rows": ROW_LIMIT}, ("sql",)),
]
TOOLS.extend([
    tool("find_objects", "按表名或字段名搜索已授权达梦模式。", {"schema": OBJECT_NAME, "keyword": OBJECT_NAME, "max_rows": ROW_LIMIT}, ("schema", "keyword")),
    tool("open_table", "在 DBeaver 中定位并打开已授权连接的表对象。", {"schema": OBJECT_NAME, "table": OBJECT_NAME}, ("schema", "table"), read_only=False),
    tool("list_sql_history", "查看最近手动 SQL 的执行摘要。", {}),
    tool("focus_sql_history", "在仍打开的标签页定位执行过的 SQL。", {"execution_id": RESULT_ID}, ("execution_id",), read_only=False),
    tool("list_open_results", "列出已打开的 SQL 编辑器结果及其标识。", {}),
    tool("compare_results", "按键列比较两个已加载的结果，只返回差异数量。", {
        "left_result_id": RESULT_ID, "right_result_id": RESULT_ID, "key_column": OBJECT_NAME
    }, ("left_result_id", "right_result_id", "key_column")),
    tool("export_current_result", "把当前结果自动保存到下载目录的 CSV，列序号从 1 开始。", {
        "columns": {"type": "array", "minItems": 1, "maxItems": 30, "items": {"type": "integer", "minimum": 1}}
    }, ("columns",), read_only=False),
    tool("get_export_status", "查询当前连接最近的本地 CSV 导出状态。", {}),
])
TOOLS.extend([
    tool("table_details", "查看表的字段注释、主键、外键和索引。", {"schema": OBJECT_NAME, "table": OBJECT_NAME}, ("schema", "table")),
    tool("start_query", "在独立只读事务中启动可跟踪、可取消的后台查询。",
         {"sql": {"type": "string", "maxLength": 16000}, "max_rows": ROW_LIMIT}, ("sql",)),
    tool("get_query_status", "查看本 MCP 启动的后台查询状态。", {"query_id": RESULT_ID}, ("query_id",)),
    tool("cancel_query", "取消本 MCP 启动的后台查询。", {"query_id": RESULT_ID}, ("query_id",), read_only=False),
])
for definition in TOOLS:
    if definition["name"] not in {"list_connections", "get_service_status", "get_call_log"}:
        definition["inputSchema"]["properties"] = {
            **definition["inputSchema"]["properties"], "connection_id": {"type": "string", "maxLength": 80}
        }
TOOL_NAMES = {definition["name"] for definition in TOOLS}


def call_plugin(name, arguments):
    configured = os.environ.get("DBEAVER_READONLY_MCP_DIR", "")
    directory = Path(configured) if configured.strip() else Path.home() / ".dbeaver-readonly-mcp"
    address = directory / "mcp.sock"
    request = json.dumps({"name": name, "arguments": arguments}, ensure_ascii=False).encode("utf-8") + b"\n"
    if len(request) > MAX_REQUEST_BYTES:
        return {"error": "MCP 请求超过大小限制。"}
    try:
        folder_info = directory.lstat()
        socket_info = address.lstat()
        if not (
            stat.S_ISDIR(folder_info.st_mode)
            and stat.S_IMODE(folder_info.st_mode) == 0o700
            and folder_info.st_uid == os.getuid()
            and stat.S_ISSOCK(socket_info.st_mode)
            and stat.S_IMODE(socket_info.st_mode) == 0o600
            and socket_info.st_uid == os.getuid()
        ):
            return {"error": "DBeaver 本地套接字的所有者或权限不符合要求。"}
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
            client.settimeout(35)
            client.connect(str(address))
            client.sendall(request)
            with client.makefile("rb") as response:
                raw = response.readline(MAX_REPLY_BYTES)
                if not raw.endswith(b"\n"):
                    return {"error": "DBeaver 返回的结果不完整或超过大小限制。"}
                reply = json.loads(raw)
                if not isinstance(reply, dict) or reply.get("protocol") != 4:
                    return {"error": "请把 DBeaver 插件更新到 0.4.0 后重新启动服务。当前响应未通过隐私协议检查。"}
                if not ("data" in reply or isinstance(reply.get("error"), str)):
                    return {"error": "DBeaver 返回了无法识别的 MCP 响应。"}
                return reply
    except (FileNotFoundError, ConnectionRefusedError):
        if name == "get_service_status":
            return {"data": {"running": False, "connection_available": False}}
        return {"error": "DBeaver 只读 MCP 未启动，请检查应用和连接授权。"}
    except TimeoutError:
        return {"error": "等待 DBeaver 超时，请缩小查询范围并检查连接状态。"}
    except (OSError, ValueError):
        return {"error": "无法读取 DBeaver 的本地 MCP 响应。"}


def error(code, message, request_id=None):
    return {"jsonrpc": "2.0", "id": request_id, "error": {"code": code, "message": message}}


def result(request_id, payload):
    return {"jsonrpc": "2.0", "id": request_id, "result": payload}


OUTPUT_LOCK = threading.Lock()
STATE_LOCK = threading.Lock()
WORKERS_LOCK = threading.Lock()
WORKERS = set()
CONTROL_TOOLS = {"get_service_status", "get_query_status", "cancel_query"}
TOOL_SLOTS = threading.BoundedSemaphore(8)
CONTROL_SLOTS = threading.BoundedSemaphore(4)
CANCELLED = set()
MAX_PENDING_CANCELS = 256
WORKER_JOIN_SECONDS = 40


def emit(response):
    """Replies may come from a tool thread, so lines must never interleave."""
    with OUTPUT_LOCK:
        print(json.dumps(response, ensure_ascii=False), flush=True)


def remember_cancelled(arguments):
    if not isinstance(arguments, dict):
        return
    target = arguments.get("requestId")
    if not isinstance(target, (str, int)) or isinstance(target, bool):
        return
    with STATE_LOCK:
        if len(CANCELLED) >= MAX_PENDING_CANCELS:
            CANCELLED.clear()
        CANCELLED.add(target)


def start_tool(request_id, name, tool_arguments):
    slots = CONTROL_SLOTS if name in CONTROL_TOOLS else TOOL_SLOTS
    if not slots.acquire(blocking=False):
        return error(-32000, "MCP 在途请求已达上限，请稍后重试。", request_id)
    with STATE_LOCK:
        CANCELLED.discard(request_id)
    worker = threading.Thread(target=run_tool, args=(request_id, name, tool_arguments, slots), daemon=True)
    with WORKERS_LOCK:
        WORKERS.add(worker)
    try:
        worker.start()
    except RuntimeError:
        with WORKERS_LOCK:
            WORKERS.discard(worker)
        slots.release()
        return error(-32000, "MCP 无法启动请求。", request_id)
    return None


def run_tool(request_id, name, tool_arguments, slots):
    try:
        reply = call_plugin(name, tool_arguments)
        with STATE_LOCK:
            cancelled = request_id in CANCELLED
            CANCELLED.discard(request_id)
        if cancelled:
            return
        if "error" in reply:
            emit(result(request_id, {"isError": True, "content": [{"type": "text", "text": reply["error"]}]}))
            return
        emit(result(request_id, {
            "content": [{"type": "text", "text": json.dumps(reply["data"], ensure_ascii=False, separators=(",", ":"))}],
        }))
    finally:
        with WORKERS_LOCK:
            WORKERS.discard(threading.current_thread())
        slots.release()


def handle(request):
    """Returns the reply to send now, or None when nothing must be sent yet."""
    if not isinstance(request, dict) or request.get("jsonrpc") != "2.0":
        return error(-32600, "JSON-RPC 请求无效。")
    request_id = request.get("id")
    method = request.get("method")
    if not isinstance(method, str):
        return error(-32600, "JSON-RPC 请求缺少方法。", request_id)
    arguments = request.get("params", {})
    if method == "notifications/cancelled":
        remember_cancelled(arguments)
        return None
    if "id" not in request:
        return None
    if not isinstance(arguments, dict):
        return error(-32602, "请求参数须为对象。", request_id)

    if method == "initialize":
        selected = arguments.get("protocolVersion")
        version = selected if selected in PROTOCOLS else PROTOCOLS[0]
        return result(request_id, {
            "protocolVersion": version,
            "capabilities": {"tools": {}},
            "serverInfo": {"name": "dbeaver-readonly-mcp", "version": "0.4.0"},
        })
    if method == "ping":
        return result(request_id, {})
    if method == "tools/list":
        return result(request_id, {"tools": TOOLS})
    if method == "tools/call":
        name = arguments.get("name")
        tool_arguments = arguments.get("arguments", {})
        if not isinstance(name, str) or name not in TOOL_NAMES or not isinstance(tool_arguments, dict):
            return error(-32602, "工具名称或参数无效。", request_id)
        return start_tool(request_id, name, tool_arguments)
    return error(-32601, "未知的 MCP 方法。", request_id)


def main():
    source = sys.stdin.buffer
    while line := source.readline(MAX_REQUEST_BYTES + 1):
        if len(line) > MAX_REQUEST_BYTES:
            while line and not line.endswith(b"\n"):
                line = source.readline(MAX_REQUEST_BYTES + 1)
            emit(error(-32600, "MCP 请求超过大小限制。"))
            continue
        try:
            response = handle(json.loads(line))
        except (ValueError, RecursionError):
            response = error(-32700, "无法解析 MCP 请求。")
        if response is not None:
            emit(response)
    # stdin closed: let tools that are already running finish so their replies are not dropped.
    with WORKERS_LOCK:
        running = list(WORKERS)
    for worker in running:
        worker.join(timeout=WORKER_JOIN_SECONDS)


if __name__ == "__main__":
    main()

