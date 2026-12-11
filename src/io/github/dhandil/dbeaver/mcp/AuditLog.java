package io.github.dhandil.dbeaver.mcp;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;

final class AuditLog {
    private static final int MAX_ENTRIES = 100;
    private static final Set<String> TOOLS = Set.of(
        "list_connections", "get_service_status", "get_call_log", "connect_database", "list_schemas",
        "list_tables", "describe_table", "run_query", "get_active_editor", "get_active_result",
        "get_last_sql_error", "open_sql_draft", "find_objects", "open_table", "list_sql_history",
        "focus_sql_history", "list_open_results", "compare_results", "export_current_result", "get_export_status", "table_details", "start_query", "get_query_status", "cancel_query"
    );

    record Entry(String time, String tool, boolean success, long elapsedMs) {}

    private final ArrayDeque<Entry> entries = new ArrayDeque<>();

    synchronized void add(String tool, boolean success, long startNanos) {
        String name = tool != null && TOOLS.contains(tool) ? tool : "unknown";
        entries.addFirst(new Entry(Instant.now().toString(), name, success,
            (System.nanoTime() - startNanos) / 1_000_000));
        if (entries.size() > MAX_ENTRIES) {
            entries.removeLast();
        }
    }

    synchronized List<Entry> snapshot() {
        return List.copyOf(entries);
    }

    synchronized void clear() {
        entries.clear();
    }
}
