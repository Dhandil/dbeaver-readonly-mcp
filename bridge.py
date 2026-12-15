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


def array(item, limit=6):
    return {"type":"array","items":item,"minItems":1,"maxItems":limit,"uniqueItems":True}


DETAIL = {"type":"string","enum":["summary","compact","full"],"default":"compact"}
LIMIT = {"type":"integer","minimum":1,"maximum":50,"default":10}
REFRESH = {"type":"boolean","description":"跳过元数据缓存"}
TOOLS = [
    tool("get_database_context","已授权连接、活动连接与模式。需要模式列表时指定 include_schemas。",{
        "include_schemas":{"type":"boolean"},"refresh":REFRESH}),
    tool("connect_database","连接指定授权库，普通查询自动连接。",{},read_only=False),
    tool("get_call_log","最近调用与性能统计，不含原始参数。",{"max_rows":LIMIT}),
    tool("get_workspace_context","按需读取当前编辑器、当前结果摘要、最近错误、打开的结果列表。",{
        "include":array({"type":"string","enum":["editor","result","error","open_results"]},4)}),
    tool("open_sql_draft","在新标签页打开只读 SQL，不执行。",{"sql":{"type":"string","maxLength":16000}},("sql",),read_only=False),
    tool("search_objects","一次跨模式按多个中英文词搜索名称和注释。默认只返回表和视图；省略关键词可列对象。",{
        "schemas":array(OBJECT_NAME),"keywords":array(OBJECT_NAME),"kind":{"enum":["object","table","view","column"]},
        "detail":DETAIL,"max_rows":LIMIT,"offset":{"type":"integer","minimum":0,"maximum":10000},"refresh":REFRESH}),
    tool("get_table_info","同模式多表字段与注释，按需选择列和主外键、索引。",{
        "schema":OBJECT_NAME,"tables":array(OBJECT_NAME),"columns":array(OBJECT_NAME,30),
        "include":array({"enum":["columns","comments","primary_keys","foreign_keys","indexes"]},5),
        "detail":DETAIL,"refresh":REFRESH},("tables",)),
    tool("run_query","单条只读 SQL。auto 超过 1.5 秒转后台，按 query_id 查状态。绘图复用 chart_id。",{
        "sql":{"type":"string","maxLength":16000},"mode":{"enum":["auto","sync","background"],"default":"auto"},
        "max_rows":ROW_LIMIT},("sql",)),
    tool("open_table", "在 DBeaver 中定位并打开已授权连接的表对象。", {"schema": OBJECT_NAME, "table": OBJECT_NAME}, ("schema", "table"), read_only=False),
    tool("list_sql_history", "查看最近手动 SQL 的执行摘要。", {}),
    tool("focus_sql_history", "在仍打开的标签页定位执行过的 SQL。", {"execution_id": RESULT_ID}, ("execution_id",), read_only=False),
    tool("compare_results", "按键列比较两个已加载的结果，只返回差异数量。", {
        "left_result_id": RESULT_ID, "right_result_id": RESULT_ID, "key_column": OBJECT_NAME
    }, ("left_result_id", "right_result_id", "key_column")),
    tool("export_current_result", "把当前结果自动保存到下载目录的 CSV，列序号从 1 开始。", {
        "columns": {"type": "array", "minItems": 1, "maxItems": 30, "items": {"type": "integer", "minimum": 1}}
    }, ("columns",), read_only=False),
    tool("get_export_status", "查询当前连接最近的本地 CSV 导出状态。", {}),
]
TOOLS.extend([
    tool("count_records", "统计整张表的总行数。提供 duplicate_by 时，另返回分组重复数、涉及行数、多余行数。包含逻辑删除和空值，不支持筛选。", {
        "schema": OBJECT_NAME, "table": OBJECT_NAME,
        "duplicate_by": {"type":"array","minItems":1,"maxItems":6,"uniqueItems":True,"items":OBJECT_NAME}
    }, ("schema","table")),
    tool("get_query_status", "查看本 MCP 启动的后台查询状态。", {"query_id": RESULT_ID}, ("query_id",)),
    tool("cancel_query", "取消本 MCP 启动的后台查询。", {"query_id": RESULT_ID}, ("query_id",), read_only=False),
])
for definition in TOOLS:
    if definition["name"] not in {"get_call_log"}:
        definition["inputSchema"]["properties"] = {
            **definition["inputSchema"]["properties"], "connection_id": {"type": "string", "maxLength": 80}
        }
if os.environ.get("DBEAVER_CHAT_OWNER"):
    chart = {"type":"object","additionalProperties":False,"required":["type","x","y"],"properties":{
        "type":{"enum":["bar","horizontal","stacked","line","pie","donut","scatter","heatmap","funnel","radar","gauge"]},
        "x":{"type":"integer","minimum":0},"y":array({"type":"integer","minimum":0},10),"title":{"type":"string","maxLength":48}}}
    TOOLS.append(tool("render_chart","同一结果一次绘制 1 到 6 张图。source 为 chart_id 或附件引用，列从 0 开始。",{
        "source":{"type":"string","format":"uuid"},"charts":array(chart)},("source","charts")))

# Optional groups are advertised only when requested. Clients without list refresh can use the dispatcher.
EXTRA = {"history":["list_sql_history","focus_sql_history","get_call_log"],
         "results":["compare_results","export_current_result","get_export_status"]}
DEFERRED = {n for group in EXTRA.values() for n in group}
ALL = {t["name"]:t for t in TOOLS}
TOOLS = [t for t in TOOLS if t["name"] not in DEFERRED]
TOOLS.append(tool("load_tools","按需加载历史及调用日志(history)或比较和导出(results)。客户端未刷新时可带 action 和 arguments 调用已加载操作。",{
    "group":{"enum":list(EXTRA)},"action":{"type":"string"},"arguments":{"type":"object"}},("group",),read_only=False))
TOOL_NAMES = {definition["name"] for definition in TOOLS}


def call_plugin(name, arguments):
    configured = os.environ.get("DBEAVER_READONLY_MCP_DIR", "")
    directory = Path(configured) if configured.strip() else Path.home() / ".dbeaver-readonly-mcp"
    address = directory / "mcp.sock"
    owner = os.environ.get("DBEAVER_CHAT_OWNER")
    if owner and name in ("run_query", "count_records", "render_chart") and isinstance(arguments, dict):
        arguments = {**arguments, "_chat_owner": owner}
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
                if not isinstance(reply, dict) or reply.get("protocol") != 5:
                    return {"error": "请把 DBeaver 插件更新到 0.11.2 后重新启动服务。当前响应未通过隐私协议检查。"}
                if not ("data" in reply or isinstance(reply.get("error"), str)):
                    return {"error": "DBeaver 返回了无法识别的 MCP 响应。"}
                return reply
    except (FileNotFoundError, ConnectionRefusedError):
        if name == "get_database_context":
            return {"data": {"running": False, "connection_available": False}}
        return {"error": "DBeaver 只读 MCP 未启动，请检查应用和连接授权。"}
    except (socket.timeout, TimeoutError):
        if name == "connect_database":
            return {"error": "数据库连接等待超时（35 秒），底层可能仍在连接。请勿连续重试，请检查网络和数据库服务，必要时在 DBeaver 中手动重新连接。"}
        return {"error": "等待 DBeaver 响应超时（35 秒），操作可能仍在进行。请先检查连接和任务状态，避免重复提交。"}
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
CONTROL_TOOLS = {"get_database_context", "get_query_status", "cancel_query"}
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
            "capabilities": {"tools": {"listChanged": True}},
            "serverInfo": {"name": "dbeaver-readonly-mcp", "version": "0.11.3"},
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
        if name == "load_tools":
            group = tool_arguments.get("group")
            if not isinstance(group,str) or group not in EXTRA:
                return error(-32602,"未知工具组",request_id)
            names = EXTRA[group]
            if names[0] not in TOOL_NAMES:
                TOOLS.extend(ALL[n] for n in names)
                TOOL_NAMES.update(names)
                emit({"jsonrpc":"2.0","method":"notifications/tools/list_changed"})
            if "action" not in tool_arguments:
                return result(request_id,{"content":[{"type":"text","text":json.dumps([ALL[n] for n in names],ensure_ascii=False,separators=(",",":"))}]})
            name = tool_arguments["action"]
            tool_arguments = tool_arguments.get("arguments",{})
            if name not in names or not isinstance(tool_arguments,dict):
                return error(-32602,"无效操作",request_id)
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

