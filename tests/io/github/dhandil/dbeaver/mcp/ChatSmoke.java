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
        String filtered=Attachments.cleanSql("select a, 'abc''def', 123 from demo /* hidden */ -- more");
        check(filtered.equals("select a, ?, ? from demo"));
        for(String unsafe:List.of("select password from t","select 'open","select /* open","select token from demo")) {
            try { Attachments.cleanSql(unsafe); throw new AssertionError("未阻止不安全的 SQL 附件"); }
            catch(McpFailure expected) { }
        }
        var spec=object("source","aaaaaaaa-bbbb-cccc-dddd-ffffffffffff","type","bar","x",0,"y",List.of(1),"rows","private");
        var batch=LocalCharts.batch(object("source",text(spec,"source"),"charts",List.of(spec,spec)),2);
        check(batch.size()==2&&!batch.toString().contains("private"));
        try {LocalCharts.batch(object("charts",List.of()),2);throw new AssertionError("空图表");} catch(McpFailure expected){}
        var plan=Metadata.plan(object("schemas",List.of("A","B"),"keywords",List.of("合同","T'EST","合同"),"offset",10));
        check(plan.limit()==10 && plan.params().size()==14 && plan.sql().chars().filter(c->c=='?').count()==14);
        check(!plan.sql().contains("T'EST") && plan.sql().contains("ALL_TAB_COMMENTS") && plan.sql().contains("OFFSET 10"));
        check(Metadata.plan(object("kind","column")).sql().contains("ALL_COL_COMMENTS"));
        try {Metadata.plan(object("max_rows",51));throw new AssertionError("分页上限");} catch(McpFailure expected){}
        var log=new AuditLog();
        for(int i=0;i<2;i++){
            AuditLog.begin("private");AuditLog.cacheHit();log.add("search_objects",true,System.nanoTime());
        }
        var row=log.snapshot().getFirst();
        check(row.cacheHit() && row.duplicates()==1 && row.inputBytes()==7 && !row.toString().contains("private"));
        var sameColumn=spec.deepCopy();
        sameColumn.addProperty("x",1);
        try {LocalCharts.spec(sameColumn,2);throw new AssertionError("重复选列");} catch(McpFailure expected){}
        var safe=LocalCharts.spec(spec,2);
        check(!safe.has("rows"));
        try {LocalCharts.spec(spec,1);throw new AssertionError("绘图越界");} catch(McpFailure expected){}
        var chartItem=object("tool","render_chart","type","mcpToolCall","status","completed","server",CodexChat.MCP,
            "result",object("content",List.of(object("type","text","text",object("charts",List.of(spec,spec)).toString()))));
        var chartRow=CodexChat.visible(chartItem);
        check(chartRow.getAsJsonArray("charts").size()==2 && !chartRow.toString().contains("private"));
        var own = new DatabaseTools.TurnQueries();
        var other = new DatabaseTools.TurnQueries();
        var a = new DatabaseTools.QueryJob();
        var b = new DatabaseTools.QueryJob();
        own.add(a);
        other.add(b);
        own.cancel();
        check(a.cancelRequested() && !b.cancelRequested());
        try { own.add(new DatabaseTools.QueryJob()); throw new AssertionError("取消后不应再启动查询"); }
        catch (McpFailure expected) { }
        var tool = object("id", "item", "type", "mcpToolCall", "tool", "run_query",
            "server", CodexChat.MCP, "status", "completed", "durationMs", 35,
            "arguments", "private-input", "result", "private-output", "error", "private-error");
        var view = CodexChat.visible(tool);
        check(text(view, "text").endsWith("run_query") && !view.toString().contains("private"));
        check(CodexChat.visible(object("type", "reasoning", "content", "private")) == null);
        tool.addProperty("status", "failed");
        tool.addProperty("error", "max_rows private");
        var failure = CodexChat.visible(tool);
        check(text(failure,"reason").contains("200") && !failure.toString().contains("private"));
        for (String message : List.of("数据库正在连接","数据库连接等待超时","并发查询已达上限","请求超时")) {
            tool.addProperty("error", message + " private");
            var safeFailure = CodexChat.visible(tool);
            check(text(safeFailure,"reason").contains(message) && !safeFailure.toString().contains("private"));
        }
        var stats = object("schema","COP_OPR","table","contracts","duplicate_by",List.of("a","b"));
        check(DatabaseTools.countSql(stats).contains("GROUP BY \"a\", \"b\""));
        for (String bad : List.of("a FROM t", "password", "phone", "a,b", "a\"")) {
            stats.add("duplicate_by", object("v",List.of(bad)).get("v"));
            try { DatabaseTools.countSql(stats); throw new AssertionError("统计参数未拦截"); }
            catch (McpFailure expected) { }
        }
        stats.remove("duplicate_by");
        check(DatabaseTools.countSql(stats).startsWith("SELECT COUNT(*) FROM "));
        stats.addProperty("sql","SELECT 1");
        try { DatabaseTools.countSql(stats); throw new AssertionError("额外 SQL 未拦截"); }
        catch (McpFailure expected) { }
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
            for (String asset : List.of("echarts.js", "mermaid.js")) {
                check(ChatSmoke.class.getResource("/assistant/" + asset) != null);
            }
            try (var html = ChatSmoke.class.getResourceAsStream("/assistant/index.html")) {
                check(html != null && html.readAllBytes().length < 1_000_000);
            }
            for (String op : List.of("new","send")) {
                chat.submit(object("op", op, "model", "cached-only", "seq", 2));
                var blocked = out.poll(3, TimeUnit.SECONDS);
                check(blocked != null && text(blocked,"error").contains("模型列表"));
            }
            for (String op : List.of("open", "rename", "archive", "send", "turns", "answer", "command/exec")) {
                chat.submit(object("op", op, "seq", 1, "id", "unlisted"));
                var reply = out.poll(3, TimeUnit.SECONDS);
                check(reply != null && reply.has("error") && !text(reply, "error").contains("尚未连接"));
            }
        }
        System.out.println("通过助手历史隔离、审批范围与工具摘要过滤测试。");
    }
}
