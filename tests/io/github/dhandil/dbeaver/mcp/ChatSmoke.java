package io.github.dhandil.dbeaver.mcp;

import static io.github.dhandil.dbeaver.mcp.CodexRpc.*;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.*;
import com.google.gson.JsonObject;

public final class ChatSmoke {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("助手边界检查失败");
    }

    public static void main(String[] args) throws Exception {
        var tool = object("id", "item", "type", "mcpToolCall", "tool", "run_query",
            "server", CodexChat.MCP, "status", "completed", "durationMs", 35,
            "arguments", "private-input", "result", "private-output", "error", "private-error");
        var view = CodexChat.visible(tool);
        check(text(view, "text").endsWith("run_query") && !view.toString().contains("private"));
        check(CodexChat.visible(object("type", "reasoning", "content", "private")) == null);
        var user = object("type", "userMessage", "content", List.of(object("type", "text", "text", "问题"),
            object("type", "image", "url", "private")));
        check("问题".equals(text(CodexChat.visible(user), "text")));

        var p = object("mode", "form", "message", "确认？", "requestedSchema",
            object("type", "object", "properties", object()), "serverName", CodexChat.MCP);
        var req = object("method", "mcpServer/elicitation/request", "id", "a", "params", p);
        check(CodexChat.question(req) != null);
        check("accept".equals(text(CodexChat.decision(req, "允许一次"), "action")));
        check("decline".equals(text(CodexChat.decision(req, "拒绝"), "action")));
        req.getAsJsonObject("params").addProperty("mode", "url");
        check(CodexChat.question(req) == null);
        check("decline".equals(text(CodexChat.decision(req, "允许一次"), "action")));
        req.addProperty("method", "item/fileChange/requestApproval");
        check("decline".equals(text(CodexChat.decision(req, "允许一次"), "decision")));
        req.addProperty("method", "item/permissions/requestApproval");
        check(CodexChat.decision(req, "允许一次").getAsJsonObject("permissions").isEmpty());
        var options = object("id", "q", "question", "请选择", "options", List.of(object("label", "选项一")));
        req = object("method", "item/tool/requestUserInput", "id", 1, "params", object("questions", List.of(options)));
        check(CodexChat.decision(req, "选项一").getAsJsonObject("answers").has("q"));
        check(CodexChat.decision(req, "未提供的选项").getAsJsonObject("answers").isEmpty());

        var out = new LinkedBlockingQueue<JsonObject>();
        try (var chat = new CodexChat(Path.of("."), out::offer)) {
            for (String op : List.of("open", "rename", "archive", "send", "turns", "answer", "command/exec")) {
                chat.submit(object("op", op, "seq", 1, "id", "unlisted"));
                var reply = out.poll(3, TimeUnit.SECONDS);
                check(reply != null && reply.has("error") && !text(reply, "error").contains("尚未连接"));
            }
        }
        System.out.println("通过助手历史隔离、审批范围与工具摘要过滤测试。");
    }
}
