package io.github.dhandil.dbeaver.mcp;

import com.google.gson.*;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import static io.github.dhandil.dbeaver.mcp.CodexRpc.*;

/** A chart request contains only a local reference and column positions, never rows. */
final class LocalCharts {
    static final ConcurrentHashMap<String,Attachments> views = new ConcurrentHashMap<>();
    private static final Set<String> TYPES = Set.of("bar","horizontal","stacked","line","pie","donut",
        "scatter","heatmap","funnel","radar","gauge");

    static JsonObject render(JsonObject args) {
        var view = views.get(text(args,"_chat_owner"));
        if (view == null) throw new McpFailure("请在 DBeaver 助手中绘图。");
        var data = view.chart(text(args,"source"));
        if (data.rows().isEmpty()) throw new McpFailure("没有可绘制的数据。");
        return object("charts",batch(args,data.columns().size()),"status","已提交本地绘图");
    }

    static JsonArray batch(JsonObject args,int size) {
        if(!(args.get("charts") instanceof JsonArray items)||items.isEmpty()||items.size()>6)
            throw new McpFailure("一次可绘制 1 至 6 张图。");
        var result=new JsonArray();
        for(var raw:items){
            var chart=raw.getAsJsonObject().deepCopy();
            chart.addProperty("source",text(args,"source"));
            result.add(spec(chart,size));
        }
        return result;
    }

    private static int index(JsonElement value,int size) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
            || !value.getAsString().matches("[0-9]{1,3}") || value.getAsInt()>=size)
            throw new McpFailure("列序号越界，请从 0 开始。");
        return value.getAsInt();
    }

    static JsonObject spec(JsonObject args,int size) {
        String source=text(args,"source"), type=text(args,"type");
        if(!source.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}") || !TYPES.contains(type)
            || !(args.get("y") instanceof JsonArray ys) || ys.isEmpty() || ys.size()>10
            || (type.equals("heatmap") && ys.size()<2) || (type.equals("radar") && ys.size()<3))
            throw new McpFailure("请提供有效的结果引用、图表类型和数值列。");
        var cols=new JsonArray();
        int x=index(args.get("x"),size);
        for(var y:ys) {
            int column=index(y,size);
            if(column==x)throw new McpFailure("分类列和数值列不能相同，请核对查询列顺序，列号从 0 开始。");
            cols.add(column);
        }
        String title=text(args,"title");
        if(title.length()>48 || WorkbenchTools.allowedScalar(title)==null) title="";
        return object("source",source,"type",type,"x",x,"y",cols,"title",title);
    }

    static void decorate(JsonObject item,JsonObject row) {
        String tool=text(item,"tool");
        if(!tool.equals("get_query_status") && !tool.equals("run_query") && !tool.equals("render_chart"))return;
        try {
            var result=item.getAsJsonObject("result");
            var content=result.getAsJsonArray("content");
            var data=JsonParser.parseString(text(content.get(0).getAsJsonObject(),"text")).getAsJsonObject();
            if(data.get("summary") instanceof JsonObject summary)data=summary;
            if(tool.equals("render_chart")){
                var list=new JsonArray();
                for(var chart:data.getAsJsonArray("charts"))list.add(spec(chart.getAsJsonObject(),1000));
                row.add("charts",list);
            }
            else if(text(data,"chart_id").matches("[a-f0-9-]{36}"))row.addProperty("source",text(data,"chart_id"));
        } catch(RuntimeException ignored) {
            // Historical calls can lack content. Never pass through an unrecognized payload.
        }
    }
}
