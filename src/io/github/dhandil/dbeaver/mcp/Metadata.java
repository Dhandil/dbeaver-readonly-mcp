package io.github.dhandil.dbeaver.mcp;

import com.google.gson.*;
import java.util.*;
import java.sql.SQLException;
import org.jkiss.dbeaver.DBException;
import static io.github.dhandil.dbeaver.mcp.CodexRpc.*;
import static io.github.dhandil.dbeaver.mcp.DatabaseTools.requiredText;

/** Cache belongs to one approved profile. Never cache business query results. */
final class Metadata {
    private final DatabaseTools db;
    private record Cached(long time,Object result) {}
    private final Map<String,Cached> cache=new LinkedHashMap<>(32,0.75f,true);
    private Object source;
    Metadata(DatabaseTools db){this.db=db;}
    synchronized void clear(){cache.clear();source=null;}

    static List<String> strings(JsonObject args,String key,int limit){
        if(!args.has(key))return List.of();
        if(!(args.get(key) instanceof JsonArray a)||a.isEmpty()||a.size()>limit)
            throw new McpFailure(key+" 必须为 1 至 "+limit+" 项。");
        var items=new LinkedHashSet<String>();
        for(var raw:a){
            if(!raw.isJsonPrimitive()||!raw.getAsJsonPrimitive().isString()||raw.getAsString().isBlank()
                ||raw.getAsString().length()>128)throw new McpFailure("无效名称或关键词。");
            items.add(raw.getAsString());
        }
        return List.copyOf(items);
    }

    static int number(JsonObject args,String key,int fallback,int min,int max){
        if(!args.has(key))return fallback;
        if(!text(args,key).matches("[0-9]{1,5}"))throw new McpFailure("分页参数无效。");
        int n=args.get(key).getAsInt();
        if(n<min||n>max)throw new McpFailure("分页超出范围。");
        return n;
    }

    Object load(String op,JsonObject args)throws SQLException,DBException{
        var options=new TreeMap<>(args.asMap());
        options.remove("refresh");
        String key=op+new Gson().toJson(options);
        synchronized(this){
            if(!db.connected()||source!=db.container.getDataSource()||"true".equals(text(args,"refresh")))clear();
            var hit=cache.get(key);
            if(hit!=null && System.nanoTime()-hit.time()<60_000_000_000L){
                AuditLog.cacheHit();
                return hit.result();
            }
        }
        Object value=switch(op){
            case "schemas" -> db.schemas();
            case "search_objects" -> search(args);
            default -> info(args);
        };
        synchronized(this){
            if(source!=db.container.getDataSource())clear();
            source=db.container.getDataSource();
            if(cache.size()>=48)cache.remove(cache.keySet().iterator().next());
            if(source!=null)cache.put(key,new Cached(System.nanoTime(),value));
        }
        return value;
    }

    record Plan(String sql,List<String> params,int limit) {}
    static Plan plan(JsonObject args){
        int limit=number(args,"max_rows",10,1,50),offset=number(args,"offset",0,0,10000);
        String kind=text(args,"kind");
        boolean col="column".equals(kind);
        if(!Set.of("","object","table","view","column").contains(kind))throw new McpFailure("对象类型无效。");
        var terms=strings(args,"keywords",6);
        var schemas=strings(args,"schemas",6);
        var values=new ArrayList<String>();
        var where=new ArrayList<String>();
        String name=col?"COLUMN_NAME":"TABLE_NAME";
        String base=col?"ALL_COL_COMMENTS":"ALL_TAB_COMMENTS";
        String columns=col?"OWNER,TABLE_NAME,COLUMN_NAME":"OWNER,TABLE_NAME,TABLE_TYPE";
        if(!schemas.isEmpty()){
            where.add("OWNER IN ("+String.join(",",Collections.nCopies(schemas.size(),"?"))+")");
            values.addAll(schemas);
        }else where.add("OWNER NOT IN ('SYS','SYSDBA','SYSTEM','SYSAUDITOR','SYSSSO')");
        if(!col)where.add(switch(kind){case "table"->"TABLE_TYPE='TABLE'";case "view"->"TABLE_TYPE='VIEW'";default->"TABLE_TYPE IN ('TABLE','VIEW')";});
        var rank=new StringBuilder("CASE ");
        var ranks=new ArrayList<String>();
        var matches=new ArrayList<String>();
        for(String term:terms){
            String t=term.toUpperCase(Locale.ROOT);
            matches.add("(INSTR(UPPER("+name+"),?)>0 OR INSTR(UPPER(COMMENTS),?)>0)");
            values.add(t);values.add(t);
            rank.append("WHEN UPPER("+name+")=? OR UPPER(COMMENTS)=? THEN 0 ");
            ranks.add(t);ranks.add(t);
        }
        String order="";
        if(!matches.isEmpty()){
            where.add("("+String.join(" OR ",matches)+")");
            values.addAll(ranks);
            for(String term:terms){
                rank.append("WHEN INSTR(UPPER("+name+"),?)=1 OR INSTR(UPPER(COMMENTS),?)=1 THEN 1 ");
                values.add(term.toUpperCase(Locale.ROOT));values.add(term.toUpperCase(Locale.ROOT));
            }
            order=rank+"ELSE 2 END, ";
        }
        String sql="SELECT "+columns+",COMMENTS FROM "+base+" WHERE "+String.join(" AND ",where)
            +" ORDER BY "+order+"LENGTH("+name+"),"+columns+" OFFSET "+offset+" ROWS FETCH NEXT "+(limit+1)+" ROWS ONLY";
        return new Plan(sql,values,limit);
    }

    private Object search(JsonObject args)throws SQLException,DBException{
        var p=plan(args);
        var result=db.read(p.sql,p.params,p.limit);
        var rows=new ArrayList<List<String>>();
        boolean summary="summary".equals(text(args,"detail"));
        for(var row:result.rows()){
            var copy=new ArrayList<String>();
            for(String v:row.subList(0,summary?3:4))copy.add(WorkbenchTools.allowedScalar(v));
            rows.add(copy);
        }
        return new DatabaseTools.Results(result.columns().subList(0,summary?3:4),rows,result.truncated());
    }

    private Object info(JsonObject args)throws DBException,SQLException{
        String schema=requiredText(args,"schema",128);
        var tables=strings(args,"tables",6);
        if(tables.isEmpty())throw new McpFailure("请指定表名。");
        var columns=strings(args,"columns",30);
        var include=strings(args,"include",5);
        boolean full="full".equals(text(args,"detail")),summary="summary".equals(text(args,"detail"));
        if(include.isEmpty())include=full?List.of("columns","comments","primary_keys","foreign_keys","indexes"):List.of("columns","comments");
        var out=new LinkedHashMap<String,Object>();
        int bytes=0;
        for(String table:tables){
            var entry=new LinkedHashMap<String,Object>();
            if(include.contains("columns")||include.contains("comments")){
                var params=new ArrayList<>(List.of(schema,table));
                params.addAll(columns);
                String filter=columns.isEmpty()?"":" AND c.COLUMN_NAME IN ("+String.join(",",Collections.nCopies(columns.size(),"?"))+")";
                String sql="SELECT c.COLUMN_NAME"+(summary?"":",c.DATA_TYPE")+(full?",c.DATA_LENGTH,c.NULLABLE":"")
                    +(include.contains("comments")&&!summary?",d.COMMENTS":"")
                    +" FROM ALL_TAB_COLUMNS c LEFT JOIN ALL_COL_COMMENTS d ON c.OWNER=d.OWNER AND c.TABLE_NAME=d.TABLE_NAME AND c.COLUMN_NAME=d.COLUMN_NAME"
                    +" WHERE c.OWNER=? AND c.TABLE_NAME=?"+filter+" ORDER BY c.COLUMN_ID";
                var r=db.read(sql,params,full?200:80);
                var safe=r.rows().stream().map(row->row.stream().map(WorkbenchTools::allowedScalar).toList()).toList();
                entry.put("columns",new DatabaseTools.Results(r.columns(),safe,r.truncated()));
            }
            if(include.stream().anyMatch(Set.of("primary_keys","foreign_keys","indexes")::contains)){
                var details=(Map<?,?>)db.tableDetails(object("schema",schema,"table",table,"include",include.stream().filter(Set.of("primary_keys","foreign_keys","indexes")::contains).toList()));
                for(String k:include)if(!entry.containsKey(k)&&details.containsKey(k))entry.put(k,details.get(k));
            }
            bytes+=new Gson().toJson(entry).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if(bytes>(full?140000:40000))throw new McpFailure("元数据过大，请减少表或指定 columns。");
            out.put(table,entry);
        }
        return out;
    }
}
