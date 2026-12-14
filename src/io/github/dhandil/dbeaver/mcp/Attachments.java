package io.github.dhandil.dbeaver.mcp;

import com.google.gson.*;
import java.util.*;
import java.util.concurrent.Callable;
import org.eclipse.jface.text.ITextSelection;
import org.jkiss.dbeaver.ui.editors.sql.SQLEditor;
import static io.github.dhandil.dbeaver.mcp.CodexRpc.*;

final class Attachments {
    record Task(DatabaseTools db, Callable<Entry> load) {}
    record Entry(DatabaseTools db, String title, String body, DatabaseTools.Results data) {}
    private final Map<String,Entry> items = new LinkedHashMap<>();

    static String name(String s) {
        if (s == null || !s.matches("[\\p{L}_][\\p{L}\\p{N}_$# ]{0,127}") || WorkbenchTools.privateField(s))
            throw new McpFailure("名称包含不可共享的内容。");
        return s;
    }

    static String cleanSql(String sql) {
        if (sql == null || sql.isBlank() || sql.length()>16000) throw new McpFailure("请选择不超过 16000 字的 SQL。");
        // Remove literals and comments with a single pass. Reject incomplete quotes and alternate delimiters.
        if(sql.matches("(?is).*(\\bq'|\\\\).*")) throw new McpFailure("请移除特殊引号和转义序列。");
        var out = new StringBuilder();
        for(int i=0;i<sql.length();) {
            char c=sql.charAt(i++);
            if (c=='-' && sql.startsWith("-",i)) {
                int end=sql.indexOf('\n',i);
                i=end<0?sql.length():end;
            } else if(c=='/' && sql.startsWith("*",i)) {
                int end=sql.indexOf("*/",i+1);
                if(end<0 || sql.substring(i+1,end).contains("/*")) throw new McpFailure("注释不完整或存在嵌套。");
                i=end+2;
                out.append(' ');
            } else if(c=='\'' || c=='"') {
                int start=i;
                while(true) {
                    int end=sql.indexOf(c,i);
                    if(end<0) throw new McpFailure("请选择包含完整引号的 SQL。");
                    i=end+1;
                    if(i>=sql.length() || sql.charAt(i)!=c) break;
                    i++;
                }
                if(c=='"') out.append('"').append(name(sql.substring(start,i-1))).append('"');
                else out.append('?');
            } else if(c=='$' || c=='@' || c=='\\' || c=='`') throw new McpFailure("SQL 包含不支持的引用，请先移除。");
            else out.append(c);
        }
        String clean=out.toString().replaceAll("(?<![\\p{L}_])\\d+(?:\\.\\d+)?","?").strip();
        if(clean.isEmpty() || WorkbenchTools.privateField(clean) || clean.matches("(?is).*(jdbc:|://|bearer\\s|identified\\s+by|[A-Za-z0-9]{32}).*"))
            throw new McpFailure("SQL 为空或可能含有敏感内容。");
        return clean;
    }

    static Task text(DatabaseTools db,String title,String body) {
        return new Task(db,()->new Entry(db,title,body,null));
    }

    static Task table(DatabaseTools db,String schema,String table,String type) {
        return new Task(db,()-> {
            var data=(Map<?,?>)db.tableDetails(object("schema",schema,"table",table));
            var body=new StringBuilder();
            for(var part:data.entrySet()) {
                body.append(part.getKey()).append(":\n");
                for(Object field:(List<?>)part.getValue()) {
                    var line=new ArrayList<String>();
                    ((Map<?,?>)field).forEach((k,v)->{
                        if(!"remarks".equals(k) && !WorkbenchTools.privateField(v.toString())) line.add(k+"="+v);
                    });
                    if(!line.isEmpty()) body.append(String.join(" ",line)).append('\n');
                }
            }
            return new Entry(db,type+" "+schema+"."+table,body.toString(),null);
        });
    }

    static Task editor(SQLEditor editor,String op) {
        if(editor==null) throw new McpFailure("请打开已授权连接的 SQL 编辑器。");
        var db=McpPlugin.instance().contextSource(editor.getDataSourceContainer());
        if(op.equals("error")) return new Task(db,()->{
            var summary=(Map<?,?>)db.lastError();
            if(!Boolean.TRUE.equals(summary.get("available"))) throw new McpFailure("此连接暂无 SQL 报错。");
            return new Entry(db,"最近 SQL 报错",summary.toString(),null);
        });
        if(op.equals("selection") || op.equals("statement")) {
            if(!(editor.getSelectionProvider().getSelection() instanceof ITextSelection sel))
                throw new McpFailure("请先在 SQL 编辑器中选择文字或定位光标。");
            if(op.equals("selection")) return text(db,"选中 SQL",cleanSql(sel.getText()));
            var query=editor.extractQueryAtPos(sel.getOffset());
            return text(db,"当前 SQL",cleanSql(query==null?null:query.getText()));
        }
        var controller=editor.getResultSetController();
        if(controller==null || controller.getModel().getVisibleAttributeCount()==0 || controller.getModel().isDirty())
            throw new McpFailure("请打开已加载且没有未保存修改的查询结果。");
        var model=controller.getModel();
        var attrs=model.getVisibleAttributes();
        var cols=new ArrayList<String>();
        var rows=new ArrayList<List<String>>();
        if(op.equals("cells")) {
            var sel=controller.getSelection();
            if(sel==null || sel.isEmpty() || sel.size()>10000) throw new McpFailure("请选择 1 至 10000 个单元格。");
            var selected=new TreeMap<Integer,TreeMap<Integer,String>>();
            for(Object element:sel.toList()) {
                var attr=sel.getElementAttribute(element);
                var row=sel.getElementRow(element);
                int col=attrs.indexOf(attr);
                if(row==null || col<0 || WorkbenchTools.privateField(attr.getLabel()) || WorkbenchTools.privateField(attr.getName())) continue;
                selected.computeIfAbsent(row.getVisualNumber(),k->new TreeMap<>()).put(col,local(model.getCellValue(attr,row)));
            }
            var ids=new TreeSet<Integer>();
            selected.values().forEach(r->ids.addAll(r.keySet()));
            for(int col:ids) cols.add(label(attrs.get(col).getName(),col));
            if(ids.size()>64 || selected.size()>2000 || ids.size()*selected.size()>20000)
                throw new McpFailure("选区跨度过大，请减少行或列。");
            for(var r:selected.values()) rows.add(ids.stream().map(r::get).toList());
        } else {
            if(model.getRowCount()>2000 || attrs.size()>64) throw new McpFailure("结果引用限 2000 行、64 列，请改选部分数据。");
            for(var attr:attrs) cols.add(label(attr.getName(),cols.size()));
            for(var row:model.getAllRows()) {
                var values=new ArrayList<String>();
                for(var attr:attrs) values.add(local(model.getCellValue(attr,row)));
                rows.add(values);
            }
        }
        if(cols.isEmpty() || rows.isEmpty()) throw new McpFailure("没有可用的结果。");
        var data=new DatabaseTools.Results(cols,rows,false);
        if(new Gson().toJson(data).length()>500000) throw new McpFailure("结果过大，请减少选中范围。");
        String title=op.equals("cells")?"选中数据":"结果集";
        String body="已加载选区 "+rows.size()+" 行，列 "+cols;
        if(op.equals("cells") && rows.size()*cols.size()<=30) {
            body+="\n脱敏预览（仅短数值，其余隐藏）"+rows.stream().map(r->r.stream()
                .map(v->v!=null && v.matches("-?\\d{1,6}(?:\\.\\d{1,6})?")?v:"***").toList()).toList();
        }
        String summary=body;
        return new Task(db,()->new Entry(db,title,summary,data));
    }

    private static String label(String value,int index) {
        try { return name(value); } catch(McpFailure ex) {return "列"+(index+1);}
    }
    private static String local(Object value) {
        if(value instanceof java.util.Date) return value.toString();
        return WorkbenchTools.allowedScalar(value);
    }

    static void check(DatabaseTools db) {
        if(!McpPlugin.instance().valid(db)) throw new McpFailure("授权已变更，请重新添加上下文。");
    }

    synchronized JsonObject add(Entry e) {
        check(e.db);
        items.entrySet().removeIf(i->!McpPlugin.instance().valid(i.getValue().db));
        String key=items.entrySet().stream().filter(i->i.getValue().equals(e)).map(Map.Entry::getKey)
            .findFirst().orElseGet(()->UUID.randomUUID().toString());
        if(items.size()>=48 && !items.containsKey(key)) {
            String oldest=items.keySet().iterator().next();
            items.remove(oldest);
        }
        items.put(key,e);
        return describe(key,e);
    }
    private JsonObject describe(String key,Entry e) {
        String body=e.body.length()>7000?e.body.substring(0,7000)+"…（已截断）":e.body;
        String title=e.db.connectionName()+" · "+e.title;
        if(e.data!=null) body+="\n本地绘图引用 "+key;
        return object("key",key,"title",title,"body",body,"chart",e.data!=null);
    }
    synchronized boolean valid(String key) {
        Entry e = items.get(key);
        return e != null && McpPlugin.instance().valid(e.db);
    }

    synchronized void discard(String key) { items.remove(key); }

    synchronized void prepare(JsonObject req) {
        if(!(req.get("attachments") instanceof JsonArray keys) || keys.isEmpty()) return;
        var list=new JsonArray();
        for(var raw:keys) {
            String key=raw.getAsString();
            Entry e=items.get(key);
            if(e==null || list.size()>=12) throw new McpFailure("附件无效或超过 12 项。");
            check(e.db);
            var item=describe(key,e);
            list.add(object("title",item.get("title"),"body",item.get("body")));
        }
        req.addProperty("message",CodexRpc.text(req,"message")+"\n\n[DBeaver 上下文]\n"+list);
    }

    synchronized DatabaseTools.Results chart(String id) {
        Entry e=items.get(id);
        if(e!=null && e.data!=null) {check(e.db);return e.data;}
        for(var db:McpPlugin.instance().contextSources()) {
            var preview=db.preview();
            if(preview!=null && preview.chartId().equals(id)) return preview.results();
        }
        throw new McpFailure("结果已过期，请重新查询或添加引用。");
    }
}
