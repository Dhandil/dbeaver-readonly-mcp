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
    private static final String LIST_TABLES = """
        SELECT TABLE_NAME, 'TABLE' AS OBJECT_TYPE FROM ALL_TABLES WHERE OWNER = ?
        UNION ALL
        SELECT VIEW_NAME AS TABLE_NAME, 'VIEW' AS OBJECT_TYPE FROM ALL_VIEWS WHERE OWNER = ?
        ORDER BY 1
        """;
    private static final String DESCRIBE_TABLE = """
        SELECT COLUMN_ID, COLUMN_NAME, DATA_TYPE, DATA_LENGTH, DATA_PRECISION, DATA_SCALE, NULLABLE
        FROM ALL_TAB_COLUMNS
        WHERE OWNER = ? AND TABLE_NAME = ?
        ORDER BY COLUMN_ID
        """;
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    private static final int MAX_RESULT_BYTES = 180_000;
    private static final int MAX_CELL_LENGTH = 1_000;
    private static final int MAX_COLUMNS = 64;
    private static final int MAX_CONCURRENT_SESSIONS = 4;

    record Results(List<String> columns, List<List<String>> rows, boolean truncated) {}
    record Preview(String connection, String sql, Instant time, Results results) {}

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
        if (!connected() && !container.isConnecting()) {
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
            case "get_service_status" -> status();
            case "get_call_log" -> audit.snapshot();
            case "connect_database" -> connect();
            case "get_active_editor" -> workbench.activeEditor();
            case "get_active_result" -> workbench.activeResult();
            case "get_last_sql_error" -> workbench.lastError();
            case "open_sql_draft" -> workbench.openDraft(ReadOnlySql.validate(requiredText(arguments, "sql", 16_000)));
            case "list_connections" -> List.of(Map.of("name", connectionName(), "database", "DM8",
                "connected", connected()));
            case "list_schemas" -> read(LIST_SCHEMAS, List.of(), rowLimit(arguments));
            case "list_tables" -> {
                String schema = requiredText(arguments, "schema", 128);
                yield read(LIST_TABLES, List.of(schema, schema), rowLimit(arguments));
            }
            case "describe_table" -> {
                String schema = requiredText(arguments, "schema", 128);
                String table = requiredText(arguments, "table", 128);
                yield read(DESCRIBE_TABLE, List.of(schema, table), rowLimit(arguments));
            }
            case "run_query" -> execute(arguments);
            case "start_query" -> startQuery(arguments);
            case "get_query_status" -> queryStatus(arguments);
            case "cancel_query" -> cancelQuery(arguments);
            case "table_details" -> tableDetails(arguments);
            case "find_objects" -> findObjects(arguments);
            case "open_table" -> openTable(arguments);
            case "list_sql_history" -> workbench.history();
            case "focus_sql_history" -> workbench.focusHistory(requiredText(arguments, "execution_id", 80));
            case "list_open_results" -> workbench.openResults();
            case "compare_results" -> workbench.compare(arguments);
            case "export_current_result" -> workbench.export(arguments);
            case "get_export_status" -> workbench.exportStatus();
            default -> throw new McpFailure("只读 MCP 不提供该工具。");
        };
    }

    private Results findObjects(JsonObject args) throws SQLException, DBException {
        String schema = requiredText(args, "schema", 128);
        String term = requiredText(args, "keyword", 128).toUpperCase(java.util.Locale.ROOT);
        String pattern = "%" + term.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        return read("""
            SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS
            WHERE OWNER = ? AND (UPPER(TABLE_NAME) LIKE ? ESCAPE '!' OR UPPER(COLUMN_NAME) LIKE ? ESCAPE '!')
            ORDER BY TABLE_NAME, COLUMN_ID
            """, List.of(schema, pattern, pattern), rowLimit(args));
    }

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

    private synchronized Object startQuery(JsonObject args) {
        ReadOnlySql.validate(requiredText(args, "sql", 16_000));
        rowLimit(args);
        if (job != null && job.running()) throw new McpFailure("这条连接已有后台查询。");
        QueryJob next = new QueryJob();
        job = next;
        Thread.startVirtualThread(() -> {
            currentJob.set(next);
            try {
                if (next.cancelRequested()) {
                    next.cancel();
                } else {
                    next.finish(execute(args));
                }
            } catch (Throwable error) {
                next.fail(next.cancelRequested(), error);
            } finally {
                currentJob.remove();
            }
        });
        return Map.of("query_id", next.id, "state", "running");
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

    private Object tableDetails(JsonObject args) throws DBException, SQLException {
        String schema = requiredText(args, "schema", 128);
        String table = requiredText(args, "table", 128);
        return inReadOnly(connection -> {
            var md = connection.getMetaData();
            String escape = md.getSearchStringEscape();
            String ownerPattern = exactPattern(schema, escape);
            String tablePattern = exactPattern(table, escape);
            try (var columns = md.getColumns(null, ownerPattern, tablePattern, "%");
                 var primary = md.getPrimaryKeys(null, schema, table);
                 var foreign = md.getImportedKeys(null, schema, table);
                 var indexes = md.getIndexInfo(null, schema, table, false, true)) {
                return Map.of(
                    "columns", fields(columns, "COLUMN_NAME", "TYPE_NAME", "COLUMN_SIZE", "NULLABLE", "REMARKS"),
                    "primary_keys", fields(primary, "PK_NAME", "COLUMN_NAME", "KEY_SEQ"),
                    "foreign_keys", fields(foreign, "FK_NAME", "FKCOLUMN_NAME", "PKTABLE_SCHEM", "PKTABLE_NAME", "PKCOLUMN_NAME", "KEY_SEQ"),
                    "indexes", fields(indexes, "INDEX_NAME", "COLUMN_NAME", "NON_UNIQUE", "ORDINAL_POSITION"));
            }
        });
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
        synchronized (this) {
            checkProfile();
            if (currentJob.get() != null && currentJob.get().cancelRequested()) throw new McpFailure("查询已取消。");
            preview = new Preview(connectionName(), sql, Instant.now(), result);
        }
        return Map.of("rows_loaded", result.rows().size(), "columns", result.columns().size(),
            "truncated", result.truncated(), "preview_in_dbeaver", true);
    }

    void start() {
        workbench.start();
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
        preview = null;
        workbench.stop();
    }

    private Results read(String sql, List<String> parameters, int maxRows) throws SQLException, DBException {
        return inReadOnly(connection -> query(connection, sql, parameters, maxRows));
    }

    /** Each query opens its own Dameng session, so the number in flight per connection stays bounded. */
    private <T> T inReadOnly(DamengReadOnly.Operation<T> operation) throws SQLException, DBException {
        if (!sessions.tryAcquire()) {
            throw new McpFailure("这条连接的并发查询已达上限，请稍后重试。");
        }
        try {
            return inSession(operation);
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

