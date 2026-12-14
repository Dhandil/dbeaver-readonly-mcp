package io.github.dhandil.dbeaver.mcp;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;

final class AuditLog {
    private static final int MAX_ENTRIES = 100;
    private static final Set<String> TOOLS = Set.of(
        "get_database_context","get_workspace_context","get_call_log","connect_database",
        "render_chart","get_table_info","run_query","open_sql_draft","search_objects","open_table",
        "list_sql_history","focus_sql_history","compare_results","export_current_result","get_export_status",
        "count_records","get_query_status","cancel_query");

    static final class Metrics {
        int input,output;
        volatile long nanos;
        boolean cached;
        String digest="";
    }
    static final ThreadLocal<Metrics> current=new ThreadLocal<>();
    private final ArrayDeque<String> fingerprints=new ArrayDeque<>();
    static void begin(String request){
        var m=new Metrics();
        var bytes=request.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        m.input=bytes.length;
        try {m.digest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(java.security.NoSuchAlgorithmException ignored) {}
        current.set(m);
    }
    static void database(long begin){var m=current.get();if(m!=null)m.nanos+=System.nanoTime()-begin;}
    static void cacheHit(){var m=current.get();if(m!=null)m.cached=true;}

    record Entry(String time,String tool,boolean success,long elapsedMs,int inputBytes,int outputBytes,
                 int estimatedTokens,boolean cacheHit,long databaseMs,int duplicates) {}
    private final ArrayDeque<Entry> entries=new ArrayDeque<>();

    synchronized void add(String tool, boolean success, long startNanos) {
        String name=tool!=null && TOOLS.contains(tool)?tool:"unknown";
        var m=current.get();
        current.remove();
        if(m==null)m=new Metrics();
        int repeats=m.digest.isEmpty()?0:java.util.Collections.frequency(fingerprints,m.digest);
        fingerprints.addFirst(m.digest);
        if(fingerprints.size()>MAX_ENTRIES)fingerprints.removeLast();
        entries.addFirst(new Entry(Instant.now().toString(),name,success,(System.nanoTime()-startNanos)/1_000_000,
            m.input,m.output,(m.input+m.output+2)/3,m.cached,m.nanos/1_000_000,repeats));
        if (entries.size() > MAX_ENTRIES) {
            entries.removeLast();
        }
    }

    synchronized List<Entry> snapshot() {
        return List.copyOf(entries);
    }

    synchronized void clear() {
        entries.clear();
        fingerprints.clear();
    }
}
