package io.github.dhandil.dbeaver.mcp;

import static io.github.dhandil.dbeaver.mcp.DamengReadOnly.TIMEOUT_SECONDS;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.ext.dameng.model.DamengExecutionContext;
import org.jkiss.dbeaver.model.DBPDataSource;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;
import org.jkiss.dbeaver.model.impl.jdbc.JDBCRemoteInstance;
import org.jkiss.dbeaver.model.runtime.VoidProgressMonitor;

final class DatabaseTools implements SocketServer.Tools {
    private static final String LIST_SCHEMAS = """
        SELECT DISTINCT OWNER AS SCHEMA_NAME
        FROM ALL_OBJECTS
        WHERE OBJECT_TYPE IN ('TABLE', 'VIEW')
        ORDER BY OWNER
        """;
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    private static final int MAX_RESULT_BYTES = 180_000;
    private static final int MAX_CELL_LENGTH = 1_000;
    private static final int MAX_COLUMNS = 64;
    private static final int MAX_CONCURRENT_SESSIONS = 4;

    record Results(List<String> columns, List<List<String>> rows, boolean truncated) {}
    record Preview(String chartId, String connection, String sql, Instant time, Results results) {}

    final DBPDataSourceContainer container;
    private final WorkbenchTools workbench;
    private final AuditLog audit;
    private volatile Preview preview;
    private QueryJob job;
    private final ThreadLocal<QueryJob> currentJob = new ThreadLocal<>();
    private final java.util.concurrent.Semaphore sessions = new java.util.concurrent.Semaphore(MAX_CONCURRENT_SESSIONS);
    private volatile boolean stopped;

    DatabaseTools(DBPDataSourceContainer container, AuditLog audit) {
        this.container = container;
        this.audit = audit;
        this.workbench = new WorkbenchTools(container);
        checkProfile();
    }

    static boolean available(DBPDataSourceContainer container) {
        return container.getDriver() != null && "dameng".equals(container.getDriver().getProviderId());
    }

    final String contextId = java.util.UUID.randomUUID().toString();

    boolean owns(DBPDataSourceContainer profile) { return !stopped && container == profile; }

    String connectionName() {
        return WorkbenchTools.connectionLabel(container);
    }

    boolean connected() {
        return container.isConnected() && container.getDataSource() != null;
    }

    private void checkProfile() {
        if (stopped || !available(container)) {
            throw new McpFailure("已授权的达梦连接不可用。");
        }
        if (container.isForceUseSingleConnection() || container.getDriver().isSingleConnection()) {
            throw new McpFailure("这个连接不能创建独立的 JDBC 会话。");
        }
        if (hasAutomation(container.getConnectionConfiguration())
            || hasAutomation(container.getActualConnectionConfiguration())) {
            throw new McpFailure("此连接配有初始化 SQL 或连接事件脚本。");
        }
    }

    private Map<String, Object> status() {
        return Map.of("running", !stopped, "connection", connectionName(),
            "connected", connected(), "connecting", container.isConnecting());
    }

    private Map<String, Object> connect() throws DBException {
        checkProfile();
        if (!connected()) {
            if (container.isConnecting()) {
                throw new McpFailure("数据库正在连接，请勿重复发起连接。若长时间无响应，请在 DBeaver 中检查连接状态。");
            }
            if (!container.isCredentialsSaved()) {
                throw new McpFailure("DBeaver 中没有此连接的已保存凭据，请先在 DBeaver 中完成认证。");
            }
            container.connect(new VoidProgressMonitor(), true, true);
        }
        if (!connected()) {
            throw new McpFailure("达梦连接尚未建立，请在 DBeaver 检查连接状态。");
        }
        return status();
    }

    private static boolean hasAutomation(DBPConnectionConfiguration configuration) {
        return configuration != null
            && (configuration.getDeclaredEvents().length != 0 || hasInitQueries(configuration));
    }

    private static boolean hasInitQueries(DBPConnectionConfiguration configuration) {
        if (configuration == null || configuration.getBootstrap() == null) {
            return false;
        }
        List<String> queries = configuration.getBootstrap().getInitQueries();
        return queries != null && queries.stream().anyMatch(query -> query != null && !query.isBlank());
    }

    @Override
    public Object call(String tool, JsonObject arguments) throws DBException, SQLException {
        checkProfile();
        return switch (tool) {
            case "connect_database" -> connect();
            case "get_workspace_context" -> workspace(arguments);
            case "open_sql_draft" -> workbench.openDraft(ReadOnlySql.validate(requiredText(arguments, "sql", 16_000)));
            case "search_objects", "get_table_info" -> metadata.load(tool,arguments);
            case "run_query" -> switch (arguments.has("mode") ? requiredText(arguments,"mode",16) : "auto") {
                case "sync" -> ownedQuery(arguments,false,false);
                case "auto", "background" -> ownedQuery(arguments,true,false);
                default -> throw new McpFailure("查询模式无效。");
            };
            case "get_query_status" -> queryStatus(arguments);
            case "cancel_query" -> cancelQuery(arguments);
            case "count_records" -> ownedQuery(arguments, false, true);
            case "open_table" -> openTable(arguments);
            case "list_sql_history" -> workbench.history();
            case "focus_sql_history" -> workbench.focusHistory(requiredText(arguments, "execution_id", 80));
            case "compare_results" -> workbench.compare(arguments);
            case "export_current_result" -> workbench.export(arguments);
            case "get_export_status" -> workbench.exportStatus();
            default -> throw new McpFailure("只读 MCP 不提供该工具。");
        };
    }

    final Metadata metadata = new Metadata(this);
    Object lastError() { checkProfile(); return workbench.lastError(); }

    private Object workspace(JsonObject args) {
        var out = new java.util.LinkedHashMap<String,Object>();
        for (String part : args.has("include") ? names(args,"include") : List.of("editor")) {
            out.put(part,switch(part) {
                case "editor" -> workbench.activeEditor();
                case "result" -> workbench.activeResult();
                case "error" -> workbench.lastError();
                case "open_results" -> workbench.openResults();
                default -> throw new McpFailure("未知工作区信息。");
            });
        }
        return out;
    }

    Results schemas() throws DBException,SQLException { return read(LIST_SCHEMAS,List.of(),200); }

    private Object openTable(JsonObject args) throws DBException {
        String schema = requiredText(args, "schema", 128);
        String table = requiredText(args, "table", 128);
        connect();
        if (!(container.getDataSource() instanceof org.jkiss.dbeaver.ext.generic.model.GenericDataSource source)) {
            throw new McpFailure("达梦连接不可用。");
        }
        var owner = source.getSchema(schema);
        var object = owner == null ? null : owner.getTable(new VoidProgressMonitor(), table);
        if (object == null) throw new McpFailure("找不到表，请使用数据库返回的原始名称。");
        var node = org.jkiss.dbeaver.runtime.DBWorkbench.getPlatform().getNavigatorModel()
            .getNodeByObject(new VoidProgressMonitor(), object, true);
        if (node == null) throw new McpFailure("DBeaver 未能定位表。");
        return workbench.openTable(node);
    }

    static final class QueryJob {
        final String id = java.util.UUID.randomUUID().toString();
        final long start = System.nanoTime();

        private String state = "running";
        private boolean cancelRequested;
        private long end;
        private Map<String, Object> result = Map.of();
        private java.sql.Statement statement;

        synchronized boolean running() {
            return "running".equals(state);
        }

        synchronized boolean cancelRequested() {
            return cancelRequested;
        }

        /** @return true when this call is the one that asked the running query to stop. */
        synchronized boolean requestCancel() {
            if (cancelRequested || !"running".equals(state)) {
                return false;
            }
            cancelRequested = true;
            return true;
        }

        /** A query that already produced its rows keeps them, even if a cancel arrives late. */
        synchronized void finish(Map<String, Object> summary) {
            if (!"running".equals(state)) {
                return;
            }
            state = "completed";
            result = summary;
            end = System.nanoTime();
        }

        synchronized void fail(boolean canceled, Throwable error) {
            if (!"running".equals(state)) {
                return;
            }
            state = canceled ? "canceled" : "failed";
            if (!canceled && error instanceof SQLException sqlError) {
                result = Map.of("error_code", sqlError.getErrorCode());
            }
            end = System.nanoTime();
        }

        synchronized void cancel() {
            if (!"running".equals(state)) {
                return;
            }
            state = "canceled";
            end = System.nanoTime();
        }

        synchronized void attach(java.sql.Statement active) {
            statement = active;
        }

        synchronized void detach(java.sql.Statement active) {
            if (statement == active) {
                statement = null;
            }
        }

        synchronized java.sql.Statement statement() {
            return statement;
        }

        synchronized Map<String, Object> describe() {
            long elapsed = (end == 0 ? System.nanoTime() : end) - start;
            return Map.of("query_id", id, "state", state,
                "cancel_requested", cancelRequested, "elapsed_ms", elapsed / 1_000_000,
                "summary", "canceled".equals(state) ? Map.of() : result);
        }
    }

    // A separate query set per assistant turn. Other clients have no owner token.
    static final class TurnQueries {
        private final java.util.Set<QueryJob> jobs = new java.util.HashSet<>();
        private boolean stopped;
        synchronized void add(QueryJob item) {
            jobs.removeIf(j -> !j.running());
            if (stopped) throw new McpFailure("本轮查询已停止。");
            jobs.add(item);
        }
        synchronized void remove(QueryJob item) { jobs.remove(item); }
        synchronized void cancel() {
            stopped = true;
            for (var item : jobs) if (item.requestCancel()) cancelStatement(item);
        }
    }
    static final java.util.concurrent.ConcurrentMap<String, TurnQueries> turns = new java.util.concurrent.ConcurrentHashMap<>();

    private Object ownedQuery(JsonObject args, boolean background, boolean count) throws DBException, SQLException {
        if (!args.has("_chat_owner")) return background ? startQuery(args, null) : count ? counts(args) : execute(args);
        var group = turns.get(requiredText(args, "_chat_owner", 64));
        if (group == null) throw new McpFailure("本轮助手查询已结束。");
        if (background) return startQuery(args, group);
        var item = new QueryJob();
        group.add(item);
        currentJob.set(item);
        args.remove("_chat_owner");
        try { return count ? counts(args) : execute(args); }
        finally { currentJob.remove(); group.remove(item); }
    }

    private Object startQuery(JsonObject args, TurnQueries group) {
        ReadOnlySql.validate(requiredText(args, "sql", 16_000));
        rowLimit(args);
        QueryJob next = new QueryJob();
        synchronized (this) {
            checkProfile();
            if (job != null && job.running()) throw new McpFailure("这条连接已有后台查询。");
            if (group != null) group.add(next);
            job = next;
        }
        var done = new java.util.concurrent.CompletableFuture<Map<String,Object>>();
        var metrics = AuditLog.current.get();
        Thread.startVirtualThread(() -> {
            if(metrics!=null)AuditLog.current.set(metrics);
            currentJob.set(next);
            try {
                if (next.cancelRequested()) {
                    next.cancel();
                } else {
                    var result=execute(args);
                    next.finish(result);
                    done.complete(result);
                }
            } catch (Throwable error) {
                next.fail(next.cancelRequested(), error);
                done.completeExceptionally(error);
            } finally {
                done.complete(next.describe());
                currentJob.remove();
                AuditLog.current.remove();
            }
        });
        if(!"background".equals(CodexRpc.text(args,"mode"))) {
            try { return done.get(1500,java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch(java.util.concurrent.TimeoutException waiting) { /* query continues */ }
            catch(InterruptedException stopped) { Thread.currentThread().interrupt(); }
            catch(java.util.concurrent.ExecutionException failed) {
                if(failed.getCause() instanceof McpFailure reason) throw reason;
                throw new McpFailure("查询未完成，请核对字段、授权和连接。");
            }
        }
        return next.describe();
    }

    private synchronized QueryJob requireQuery(JsonObject args) {
        String id = requiredText(args, "query_id", 80);
        if (job == null || !job.id.equals(id)) throw new McpFailure("这条连接没有对应的 Agent 后台查询。");
        return job;
    }

    private Object queryStatus(JsonObject args) {
        return requireQuery(args).describe();
    }

    private Object cancelQuery(JsonObject args) {
        var selected = requireQuery(args);
        if (selected.requestCancel()) {
            cancelStatement(selected);
        }
        return selected.describe();
    }

    /** The driver call stays outside every lock so it cannot wait on the query it interrupts. */
    private static void cancelStatement(QueryJob selected) {
        var statement = selected.statement();
        if (statement != null) Thread.startVirtualThread(() -> {
            try { statement.cancel(); }
            catch (SQLException ignored) {
                // The statement may have finished already. The normal timeout still applies.
            }
        });
    }

    Object tableDetails(JsonObject args) throws DBException, SQLException {
        checkProfile();
        String schema = requiredText(args, "schema", 128);
        String table = requiredText(args, "table", 128);
        var include = args.has("include") ? Metadata.strings(args,"include",5)
            : List.of("columns","primary_keys","foreign_keys","indexes");
        return inReadOnly(connection -> details(connection, schema, table, include));
    }

    private static List<String> names(JsonObject args, String key) {
        if (!(args.get(key) instanceof com.google.gson.JsonArray values) || values.isEmpty() || values.size() > 6)
            throw new McpFailure("请提供 1 至 6 个不同的名称。");
        var items = new ArrayList<String>();
        for (var value : values) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                || value.getAsString().isBlank() || value.getAsString().length() > 128 || items.contains(value.getAsString()))
                throw new McpFailure("名称无效或重复。");
            items.add(value.getAsString());
        }
        return items;
    }

    private static String identifier(String value) {
        if (!value.matches("[A-Za-z_][A-Za-z0-9_]{0,127}") || WorkbenchTools.privateField(value))
            throw new McpFailure("统计仅接受非敏感的普通标识符。");
        return '"' + value + '"';
    }

    static String countSql(JsonObject args) {
        if (!java.util.Set.of("schema","table","duplicate_by","connection_id").containsAll(args.keySet()))
            throw new McpFailure("统计工具不接受额外查询条件。");
        if (requiredText(args,"schema",128).toUpperCase(java.util.Locale.ROOT).startsWith("SYS"))
            throw new McpFailure("不提供系统模式统计。");
        String source = identifier(requiredText(args,"schema",128)) + "." + identifier(requiredText(args,"table",128));
        if (!args.has("duplicate_by")) return "SELECT COUNT(*) FROM " + source;
        String keys = names(args,"duplicate_by").stream().map(DatabaseTools::identifier)
            .collect(java.util.stream.Collectors.joining(", "));
        return "SELECT COALESCE(SUM(n),0), COUNT(CASE WHEN n>1 THEN 1 END), "
            + "COALESCE(SUM(CASE WHEN n>1 THEN n ELSE 0 END),0) FROM "
            + "(SELECT COUNT(*) n FROM " + source + " GROUP BY " + keys + ") grouped_rows";
    }

    private Object counts(JsonObject args) throws DBException, SQLException {
        String sql = countSql(args);
        var row = inReadOnly(connection -> {
            var baseTable = query(connection, "SELECT 1 FROM ALL_TABLES WHERE OWNER=? AND TABLE_NAME=?",
                List.of(args.get("schema").getAsString(), args.get("table").getAsString()), 1);
            if (baseTable.rows().isEmpty()) throw new McpFailure("仅支持可见的普通表，请确认模式和表名大小写。");
            return query(connection, sql, List.of(), 1).rows().getFirst();
        });
        long total = Long.parseLong(row.getFirst());
        if (!args.has("duplicate_by")) return Map.of("total_rows", total);
        long groups = Long.parseLong(row.get(1)), affected = Long.parseLong(row.get(2));
        return Map.of("total_rows", total, "duplicate_groups", groups,
            "affected_rows", affected, "extra_rows", affected - groups);
    }

    private static Object details(Connection connection, String schema, String table, List<String> include) throws SQLException {
        var md = connection.getMetaData();
        var data = new java.util.LinkedHashMap<String,Object>();
        if (include.contains("columns")) {
            String escape = md.getSearchStringEscape();
            try (var columns = md.getColumns(null, exactPattern(schema, escape), exactPattern(table, escape), "%")) {
                data.put("columns", fields(columns, "COLUMN_NAME", "TYPE_NAME", "COLUMN_SIZE", "NULLABLE", "REMARKS"));
            }
        }
        if (include.contains("primary_keys")) try (var keys = md.getPrimaryKeys(null, schema, table)) {
            data.put("primary_keys", fields(keys, "PK_NAME", "COLUMN_NAME", "KEY_SEQ"));
        }
        if (include.contains("foreign_keys")) try (var keys = md.getImportedKeys(null, schema, table)) {
            data.put("foreign_keys", fields(keys, "FK_NAME", "FKCOLUMN_NAME", "PKTABLE_SCHEM", "PKTABLE_NAME", "PKCOLUMN_NAME", "KEY_SEQ"));
        }
        if (include.contains("indexes")) try (var indexes = md.getIndexInfo(null, schema, table, false, true)) {
            data.put("indexes", fields(indexes, "INDEX_NAME", "COLUMN_NAME", "NON_UNIQUE", "ORDINAL_POSITION"));
        }
        return data;
    }

    private static String exactPattern(String name, String escape) {
        if (escape == null || escape.isEmpty()) {
            return name;
        }
        return name.replace(escape, escape + escape).replace("%", escape + "%").replace("_", escape + "_");
    }

    private static List<Map<String, String>> fields(ResultSet rows, String... names) throws SQLException {
        var result = new ArrayList<Map<String, String>>();
        while (result.size() < 200 && rows.next()) {
            var record = new java.util.LinkedHashMap<String, String>();
            for (String name : names) {
                String value = WorkbenchTools.allowedScalar(rows.getString(name));
                if (value != null) record.put(name.toLowerCase(java.util.Locale.ROOT), value);
            }
            result.add(record);
        }
        return result;
    }

    private Map<String, Object> execute(JsonObject arguments) throws DBException, SQLException {
        String sql = ReadOnlySql.validate(requiredText(arguments, "sql", 16_000));
        Results result = read(sql, List.of(), rowLimit(arguments));
        String chartId = java.util.UUID.randomUUID().toString();
        synchronized (this) {
            checkProfile();
            if (currentJob.get() != null && currentJob.get().cancelRequested()) throw new McpFailure("查询已取消。");
            preview = new Preview(chartId, connectionName(), sql, Instant.now(), result);
        }
        return Map.of("rows_loaded", result.rows().size(), "columns", result.columns().size(),
            "truncated", result.truncated(), "preview_in_dbeaver", true, "chart_id", chartId);
    }

    void start() {
        workbench.start();
    }

    Attachments.Task resultAttachment(String id) {
        checkProfile();
        return workbench.resultAttachment(id);
    }

    void shareResult(org.eclipse.swt.widgets.Shell shell) {
        workbench.share(shell);
    }

    Preview preview() {
        return preview;
    }

    synchronized void stop() {
        stopped = true;
        if (job != null && job.requestCancel()) {
            cancelStatement(job);
        }
        metadata.clear();
        preview = null;
        workbench.stop();
    }

    Results read(String sql, List<String> parameters, int maxRows) throws SQLException, DBException {
        return inReadOnly(connection -> query(connection, sql, parameters, maxRows));
    }

    /** Each query opens its own Dameng session, so the number in flight per connection stays bounded. */
    private <T> T inReadOnly(DamengReadOnly.Operation<T> operation) throws SQLException, DBException {
        if (!sessions.tryAcquire()) {
            throw new McpFailure("这条连接的并发查询已达上限（4 个）。请检查未完成的查询和连接状态，勿连续重试。若长期无法恢复，请保存工作后重启 DBeaver。");
        }
        try {
            long begin=System.nanoTime();
            try { return inSession(operation); } finally {AuditLog.database(begin);}
        } finally {
            sessions.release();
        }
    }

    private <T> T inSession(DamengReadOnly.Operation<T> operation) throws SQLException, DBException {
        connect();
        DBPDataSource source = container.getDataSource();
        if (source == null || !(source.getDefaultInstance() instanceof JDBCRemoteInstance jdbcInstance)) {
            throw new McpFailure("达梦连接已断开或无法建立独立会话。");
        }
        var monitor = new VoidProgressMonitor();
        var isolated = new DamengExecutionContext(jdbcInstance, "Read-Only MCP");
        try {
            checkSession(source);
            isolated.connect(monitor);
            checkSession(source);
            Connection connection = isolated.getConnectionOrNull();
            if (connection == null || connection.isClosed()) {
                throw new SQLException("DBeaver 没有建立独立的达梦会话。");
            }
            T results = DamengReadOnly.run(connection, readOnly -> {
                checkSession(source);
                return operation.read(readOnly);
            });
            checkSession(source);
            return results;
        } finally {
            isolated.close();
        }
    }

    private void checkSession(DBPDataSource source) {
        checkProfile();
        if (!connected() || container.getDataSource() != source) {
            throw new McpFailure("达梦连接在调用过程中已断开。");
        }
    }

    private Results query(Connection connection, String sql, List<String> parameters, int maxRows)
        throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(TIMEOUT_SECONDS);
            statement.setMaxRows(maxRows + 1);
            for (int index = 0; index < parameters.size(); index++) {
                statement.setString(index + 1, parameters.get(index));
            }
            var active = currentJob.get();
            if (active != null) active.attach(statement);
            try {
                if (active != null && active.cancelRequested()) throw new McpFailure("查询已取消。");
                try (var result = statement.executeQuery()) {
                    return collect(result, maxRows);
                }
            } finally {
                if (active != null) active.detach(statement);
            }
        }
    }

    private static Results collect(ResultSet result, int maxRows) throws SQLException {
        var metadata = result.getMetaData();
        int count = metadata.getColumnCount();
        if (count > MAX_COLUMNS) {
            throw new SQLException("查询结果最多返回 64 列，请明确指定所需列。");
        }
        int[] types = new int[count];
        List<String> columns = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            columns.add(metadata.getColumnLabel(index + 1));
            types[index] = metadata.getColumnType(index + 1);
        }

        List<List<String>> rows = new ArrayList<>();
        int remainingBytes = MAX_RESULT_BYTES - jsonSize(columns);
        boolean truncated = false;
        while (result.next()) {
            if (rows.size() == maxRows) {
                truncated = true;
                break;
            }
            List<String> row = new ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                boolean large = isLargeType(types[index]);
                String value = large ? "（大字段省略）" : result.getString(index + 1);
                truncated |= large;
                if (value != null && value.length() > MAX_CELL_LENGTH) {
                    int end = MAX_CELL_LENGTH;
                    if (Character.isHighSurrogate(value.charAt(end - 1))) {
                        end--;
                    }
                    value = value.substring(0, end) + "…";
                    truncated = true;
                }
                row.add(value);
            }
            remainingBytes -= jsonSize(row) + 1;
            if (remainingBytes < 0) {
                truncated = true;
                break;
            }
            rows.add(row);
        }
        return new Results(columns, rows, truncated);
    }

    private static int jsonSize(Object value) {
        return JSON.toJson(value).getBytes(StandardCharsets.UTF_8).length;
    }

    private static boolean isLargeType(int type) {
        return switch (type) {
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB, Types.CLOB,
                Types.NCLOB, Types.SQLXML, Types.JAVA_OBJECT, Types.ARRAY, Types.STRUCT -> true;
            default -> false;
        };
    }

    static String requiredText(JsonObject arguments, String key, int maxLength) {
        JsonElement value = arguments.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
            || value.getAsString().isBlank() || value.getAsString().length() > maxLength) {
            throw new McpFailure("参数 " + key + " 必须为非空字符串（最多 " + maxLength + " 个字符）。");
        }
        return value.getAsString();
    }

    private static int rowLimit(JsonObject arguments) {
        JsonElement value = arguments.get("max_rows");
        if (value == null) {
            return 50;
        }
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                int limit = value.getAsBigDecimal().intValueExact();
                if (limit >= 1 && limit <= 200) {
                    return limit;
                }
            } catch (ArithmeticException | NumberFormatException ignored) {
                // The error below also covers fractions and integer overflow.
            }
        }
        throw new McpFailure("max_rows 必须是 1 到 200 的整数。");
    }
}

