package io.github.dhandil.dbeaver.mcp;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.PlatformUI;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.qm.QMMetaEvent;
import org.jkiss.dbeaver.model.qm.QMMetaListener;
import org.jkiss.dbeaver.model.qm.QMUtils;
import org.jkiss.dbeaver.model.qm.meta.QMMStatementExecuteInfo;
import org.jkiss.dbeaver.runtime.DBWorkbench;
import org.jkiss.dbeaver.runtime.ui.UIServiceSQL;
import org.jkiss.dbeaver.ui.controls.resultset.IResultSetController;
import org.jkiss.dbeaver.ui.editors.sql.SQLEditor;

final class WorkbenchTools {
    private static final int MAX_SHARED_CELLS = 30;
    private static final int MAX_VALUE_LENGTH = 160;
    private static final int MAX_EXPORT_BYTES = 2_000_000;
    /**
     * English words match on word boundaries so KEYWORD, MONKEY and PASSENGER_NAME stay usable,
     * while KEY, SORT_KEY and HOST_NAME are still treated as sensitive.
     */
    private static final Pattern PRIVATE_FIELD = Pattern.compile(
        "(?iu)(?:^|[^\\p{L}\\p{N}])(?:pass(?:word)?|passwd|pwd|token|secret|credential|key|jdbc|url|host|"
        + "phone|mobile|e[-_]?mail|identit(?:y)?|id[-_]?card|bank|address)(?:[^\\p{L}\\p{N}]|$)"
        + "|姓名|手机|电话|邮箱|住址|身份证|证件|密码|密钥|令牌|账户|账号|银行卡"
    );
    private static final Pattern PRIVATE_VALUE = Pattern.compile(
        "(?iu)jdbc:|://|-----BEGIN|bearer\\s+|(?:password|pwd|token|secret)\\s*[:=]|"
        + "[\\w.+-]+@[\\w.-]+\\.[A-Za-z]{2,}|\\b\\d{11,19}[Xx]?\\b|"
        + "\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b|\\b[A-Za-z0-9_+/=-]{28,}\\b"
    );

    private static final Pattern ERROR_LINE = Pattern.compile("(?iu)第\\s*(\\d{1,5})\\s*行|\\bline\\s+(\\d{1,5})");
    private static final Pattern ERROR_COLUMN = Pattern.compile("(?iu)第\\s*(\\d{1,5})\\s*列|\\bcolumn\\s+(\\d{1,5})");

    private record SqlError(Instant time, int code, String category, Integer line, Integer column) {}
    private record SharedResult(SQLEditor editor, IResultSetController controller,
                                Instant expiresAt, List<SharedCell> cells) {}
    private record Execution(String id, String time, boolean success, long rows, long elapsedMs, int code, String sql) {}
    private record OpenResult(String id, SQLEditor editor, IResultSetController controller) {}
    private record ResultSnapshot(List<String> names, List<String> labels, List<List<Object>> rows) {}
    private record ExportSnapshot(List<String> headers, List<List<Object>> rows) {}
    private final java.util.ArrayDeque<Execution> executions = new java.util.ArrayDeque<>();
    private final java.util.WeakHashMap<IResultSetController, String> resultIds = new java.util.WeakHashMap<>();
    private volatile Map<String, Object> exportState = Map.of("state", "idle");

    private record SharedCell(int row, int column, String value) {}

    private final AtomicInteger drafts = new AtomicInteger();
    private final DBPDataSourceContainer approved;
    private final AtomicReference<SqlError> lastError = new AtomicReference<>();
    private final AtomicReference<SharedResult> shared = new AtomicReference<>();
    private final QMMetaListener listener = (monitor, events) -> events.forEach(this::captureError);
    private volatile boolean stopped;

    WorkbenchTools(DBPDataSourceContainer approved) {
        this.approved = approved;
    }

    void start() {
        QMUtils.registerMetaListener(listener);
    }

    void stop() {
        stopped = true;
        QMUtils.unregisterMetaListener(listener);
        lastError.set(null);
        shared.set(null);
    }

    private void captureError(QMMetaEvent event) {
        if (stopped || !(event.getObject() instanceof QMMStatementExecuteInfo query)
            || !query.isClosed() || !query.getStatement().getPurpose().isUser()) {
            return;
        }
        var connection = query.getConnection();
        if (connection == null || !approved.getId().equals(connection.getContainerId())
            || !approved.getProject().getId().equals(connection.getProjectId())) {
            return;
        }
        long closeTime = query.getCloseTime();
        if (closeTime <= 0) {
            return;
        }
        synchronized (executions) {
            String id = Long.toString(query.getObjectId());
            if (executions.stream().noneMatch(item -> item.id().equals(id))) {
                executions.addFirst(new Execution(id, Instant.ofEpochMilli(closeTime).toString(),
                    !query.hasError(), query.getFetchRowCount(), query.getDuration(), query.getErrorCode(),
                    query.getQueryString()));
                if (executions.size() > 50) executions.removeLast();
            }
        }
        if (!query.hasError()) return;
        // The native error can include SQL, connection strings and row values. Do not store it.
        String message = query.getErrorMessage();
        lastError.updateAndGet(previous -> {
            Instant time = Instant.ofEpochMilli(closeTime);
            if (previous != null && previous.time().isAfter(time)) {
                return previous;
            }
            return new SqlError(time, query.getErrorCode(), errorCategory(message),
                errorPosition(ERROR_LINE, message), errorPosition(ERROR_COLUMN, message));
        });
    }

    static String errorCategory(String message) {
        String text = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        if (text.contains("权限") || text.contains("permission") || text.contains("privilege")) {
            return "权限不足";
        }
        if (text.contains("表或视图名") || text.contains("table or view does not exist")
            || text.contains("invalid table") || text.contains("unknown table")) {
            return "表或视图不可见";
        }
        if (text.contains("列名") || text.contains("invalid column") || text.contains("unknown column")) {
            return "列名无法解析";
        }
        if (text.contains("语法") || text.contains("syntax")) {
            return "SQL 语法错误";
        }
        if (text.contains("超时") || text.contains("timeout") || text.contains("timed out")) {
            return "执行超时";
        }
        return "DBeaver 中手动执行的 SQL 失败，原始信息可在 DBeaver 查看";
    }

    private static Integer errorPosition(Pattern pattern, String message) {
        var matcher = pattern.matcher(message == null ? "" : message);
        if (!matcher.find()) {
            return null;
        }
        return Integer.valueOf(matcher.group(1) == null ? matcher.group(2) : matcher.group(1));
    }

    static String connectionLabel(DBPDataSourceContainer connection) {
        String label = allowedScalar(connection.getName());
        return label == null ? "已授权达梦连接" : label;
    }

    Object lastError() {
        SqlError error = lastError.get();
        if (error == null) {
            return Map.of("available", false);
        }
        var summary = new java.util.LinkedHashMap<String, Object>();
        summary.put("available", true);
        summary.put("time", error.time().toString());
        summary.put("error_code", error.code());
        summary.put("category", error.category());
        if (error.line() != null) {
            summary.put("line", error.line());
        }
        if (error.column() != null) {
            summary.put("column", error.column());
        }
        return summary;
    }

    Map<String, Object> activeEditor() {
        return Display.getDefault().syncCall(() -> {
            SQLEditor editor = approvedEditor();
            var result = editor.getResultSetController();
            String title = editor.getTitle();
            boolean standardTitle = title != null && (title.matches("(?:SQL Console|Script|脚本|SQL 控制台)[ -]?[0-9]{0,8}")
                || title.matches("只读 MCP SQL 草稿 [0-9]{1,8}"));
            return Map.of("available", true, "kind", "sql", "connection", connectionLabel(approved),
                "title", standardTitle ? title : "SQL 编辑器", "dirty", editor.isDirty(),
                "has_result", result != null && result.getModel().getVisibleAttributeCount() > 0);
        });
    }

    Map<String, Object> activeResult() {
        return Display.getDefault().syncCall(() -> {
            SQLEditor editor = approvedEditor();
            var controller = requireResult(editor);
            var model = controller.getModel();
            var snapshot = shared.get();
            if (snapshot != null && !Instant.now().isBefore(snapshot.expiresAt())) {
                shared.compareAndSet(snapshot, null);
                snapshot = null;
            }
            boolean valid = snapshot != null && snapshot.editor() == editor && snapshot.controller() == controller
                && !model.isDirty();
            if (valid) {
                shared.compareAndSet(snapshot, null);
            }
            return Map.of("rows_loaded", model.getRowCount(), "columns", model.getVisibleAttributeCount(),
                "shared_cells", valid ? snapshot.cells() : List.of());
        });
    }

    Map<String, Object> openDraft(String sql) {
        return Display.getDefault().syncCall(() -> {
            ensureRunning();
            if (!approved.isConnected()) {
                throw new McpFailure("请先通过 connect_database 连接已授权的达梦连接。");
            }
            var service = DBWorkbench.getService(UIServiceSQL.class);
            String title = uniqueDraftTitle();
            var editor = service.openSQLConsole(approved, null, null, title, sql);
            if (editor == null) {
                throw new McpFailure("DBeaver 未能打开新的 SQL 草稿。");
            }
            return Map.of("opened", true, "executed", false, "title", title, "connection", connectionLabel(approved));
        });
    }

    /** Draft titles outlive a restart, so skip every number an open editor already uses. */
    private String uniqueDraftTitle() {
        var taken = new java.util.HashSet<String>();
        var page = activePage();
        if (page != null) {
            for (var ref : page.getEditorReferences()) {
                if (ref.getEditor(false) instanceof SQLEditor editor && editor.getTitle() != null) {
                    taken.add(editor.getTitle());
                }
            }
        }
        String title;
        do {
            title = "只读 MCP SQL 草稿 " + drafts.incrementAndGet();
        } while (taken.contains(title));
        return title;
    }

    void share(Shell shell) {
        shared.set(null);
        SQLEditor editor = approvedEditor();
        var controller = requireResult(editor);
        var model = controller.getModel();
        if (model.isDirty()) {
            throw new McpFailure("当前结果包含未保存的本地改动。");
        }
        var selection = controller.getSelection();
        if (selection == null || selection.isEmpty() || selection.size() > MAX_SHARED_CELLS) {
            throw new McpFailure("请在已授权连接的结果表格中选择 1 至 30 个单元格。");
        }
        var cells = new ArrayList<SharedCell>();
        for (Object selected : selection.toList()) {
            var attribute = selection.getElementAttribute(selected);
            var row = selection.getElementRow(selected);
            int column = model.getVisibleAttributes().indexOf(attribute);
            if (attribute == null || row == null || column < 0 || privateField(attribute.getName())
                || privateField(attribute.getLabel())) {
                continue;
            }
            Object value = model.getCellValue(attribute, row);
            String safe = allowedScalar(value);
            if (safe != null) {
                cells.add(new SharedCell(row.getVisualNumber() + 1, column + 1, safe));
            }
        }
        if (cells.isEmpty()) {
            throw new McpFailure("所选内容没有可共享的普通单元格。");
        }
        String review = cells.stream().map(cell -> "第 " + cell.row() + " 行，第 " + cell.column()
            + " 列  " + cell.value()).collect(java.util.stream.Collectors.joining("\n"));
        if (MessageDialog.openConfirm(shell, "共享结果给 Agent",
            "请核对将要共享的单元格。确认后 60 秒内可读取一次。\n\n" + review)) {
            shared.set(new SharedResult(editor, controller, Instant.now().plusSeconds(60), List.copyOf(cells)));
        }
    }

    static String allowedScalar(Object value) {
        if (!(value instanceof String || value instanceof Number || value instanceof Boolean)) {
            return null;
        }
        String text = value.toString();
        if (text.length() > MAX_VALUE_LENGTH || text.codePoints().anyMatch(Character::isISOControl)
            || PRIVATE_VALUE.matcher(text).find()) {
            return null;
        }
        return text;
    }

    static boolean privateField(String name) {
        return name != null && PRIVATE_FIELD.matcher(name).find();
    }

    private void ensureRunning() {
        if (stopped) {
            throw new McpFailure("只读 MCP 已停止。");
        }
    }

    static SQLEditor currentEditor() {
        var window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
        var page = window == null ? null : window.getActivePage();
        return page != null && page.getActiveEditor() instanceof SQLEditor editor ? editor : null;
    }

    private SQLEditor approvedEditor() {
        ensureRunning();
        SQLEditor editor = currentEditor();
        if (editor == null || editor.getDataSourceContainer() != approved) {
            throw new McpFailure("当前没有属于已授权连接的活动 SQL 标签页。");
        }
        return editor;
    }

    Object history() {
        synchronized (executions) {
            return executions.stream().map(item -> Map.of(
                "execution_id", item.id(), "time", item.time(), "success", item.success(),
                "rows", item.rows(), "elapsed_ms", item.elapsedMs(), "error_code", item.code())).toList();
        }
    }

    Object focusHistory(String id) {
        Execution item;
        synchronized (executions) {
            item = executions.stream().filter(record -> record.id().equals(id)).findFirst().orElse(null);
        }
        if (item == null || item.sql() == null || item.sql().isBlank()) throw new McpFailure("没有此执行记录。");
        String statement = item.sql().strip();
        return Display.getDefault().syncCall(() -> {
            ensureRunning();
            var page = activePage();
            int matches = 0;
            int position = -1;
            SQLEditor target = null;
            if (page != null) {
                for (var ref : page.getEditorReferences()) {
                    if (ref.getEditor(false) instanceof SQLEditor editor && editor.getDataSourceContainer() == approved
                        && editor.getDocument() != null) {
                        String document = editor.getDocument().get();
                        int offset = document.indexOf(statement);
                        if (offset < 0) continue;
                        target = editor;
                        position = offset;
                        matches += countMatches(document, statement);
                    }
                }
                if (matches > 1) return Map.of("focused", false, "matches", matches);
                if (target != null) {
                    page.activate(target);
                    target.selectAndReveal(position, statement.length());
                    return Map.of("focused", true, "matches", 1);
                }
            }
            throw new McpFailure("该语句已不在可定位的打开标签页中。");
        });
    }

    /** A repeated statement cannot be told apart, so the caller learns how many places match. */
    private static int countMatches(String document, String statement) {
        int matches = 0;
        for (int offset = document.indexOf(statement); offset >= 0;
                offset = document.indexOf(statement, offset + statement.length())) {
            matches++;
        }
        return matches;
    }

    Object openTable(org.jkiss.dbeaver.model.navigator.DBNDatabaseNode node) {
        return Display.getDefault().syncCall(() -> {
            ensureRunning();
            org.jkiss.dbeaver.ui.navigator.NavigatorUtils.openNavigatorNode(node,
                PlatformUI.getWorkbench().getActiveWorkbenchWindow());
            return Map.of("opened", true);
        });
    }

    private static org.eclipse.ui.IWorkbenchPage activePage() {
        var window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
        return window == null ? null : window.getActivePage();
    }

    private List<OpenResult> results() {
        ensureRunning();
        var page = activePage();
        var found = new ArrayList<OpenResult>();
        if (page != null) for (var ref : page.getEditorReferences()) {
            if (!(ref.getEditor(false) instanceof SQLEditor editor) || editor.getDataSourceContainer() != approved) continue;
            var controller = editor.getResultSetController();
            if (controller == null || controller.getModel().isDirty() || controller.getModel().getVisibleAttributeCount() == 0) continue;
            found.add(new OpenResult(resultIds.computeIfAbsent(controller, ignored -> java.util.UUID.randomUUID().toString()), editor, controller));
        }
        return found;
    }

    Attachments.Task resultAttachment(String id) {
        return results().stream().filter(result -> result.id().equals(id)).findFirst()
            .map(result -> Attachments.editor(result.editor(), "result"))
            .orElseThrow(() -> new McpFailure("该结果已关闭或发生变化，请重新选择。"));
    }

    Object openResults() {
        return Display.getDefault().syncCall(() -> results().stream().map(result -> Map.of("result_id", result.id(),
            "current", result.editor() == currentEditor(), "rows_loaded", result.controller().getModel().getRowCount(),
            "columns", result.controller().getModel().getVisibleAttributeCount())).toList());
    }

    Object compare(com.google.gson.JsonObject args) {
        String left = DatabaseTools.requiredText(args, "left_result_id", 80);
        String right = DatabaseTools.requiredText(args, "right_result_id", 80);
        String key = DatabaseTools.requiredText(args, "key_column", 128);
        if (left.equals(right)) throw new McpFailure("请选择两个不同的结果。");
        var captured = Display.getDefault().syncCall(() -> {
            var open = results();
            var l = open.stream().filter(r -> r.id().equals(left)).findFirst().orElseThrow(() -> new McpFailure("左侧结果已关闭。"));
            var r = open.stream().filter(item -> item.id().equals(right)).findFirst().orElseThrow(() -> new McpFailure("右侧结果已关闭。"));
            return List.of(capture(l.controller()), capture(r.controller()));
        });
        var lm = rowsByKey(captured.get(0), key);
        var rm = rowsByKey(captured.get(1), key);
        long leftOnly = lm.keySet().stream().filter(k -> !rm.containsKey(k)).count();
        long rightOnly = rm.keySet().stream().filter(k -> !lm.containsKey(k)).count();
        long changed = lm.entrySet().stream().filter(e -> rm.containsKey(e.getKey())
            && !e.getValue().equals(rm.get(e.getKey()))).count();
        return Map.of("left_only", leftOnly, "right_only", rightOnly, "different", changed,
            "same", lm.size() - leftOnly - changed, "loaded_rows_only", true);
    }

    /** Copies what the comparison needs on the UI thread, so filtering and matching can leave it. */
    private static ResultSnapshot capture(IResultSetController controller) {
        var model = controller.getModel();
        var attributes = model.getVisibleAttributes();
        if (model.getRowCount() > 2000 || attributes.size() > 64) throw new McpFailure("对比上限为 2000 行、64 列。");
        var names = new ArrayList<String>(attributes.size());
        var labels = new ArrayList<String>(attributes.size());
        for (var attribute : attributes) {
            names.add(attribute.getName());
            labels.add(attribute.getLabel());
        }
        var rows = new ArrayList<List<Object>>();
        for (var row : model.getAllRows()) {
            var values = new ArrayList<Object>(attributes.size());
            for (var attribute : attributes) {
                values.add(boundedValue(model.getCellValue(attribute, row)));
            }
            rows.add(values);
        }
        return new ResultSnapshot(names, labels, rows);
    }

    /** Drops what the privacy filter rejects anyway, without rendering numbers on the UI thread. */
    private static Object boundedValue(Object value) {
        if (value instanceof String text) {
            return text.length() > MAX_VALUE_LENGTH ? null : text;
        }
        return value instanceof Number || value instanceof Boolean ? value : null;
    }

    /**
     * Keys only drive matching and never reach the caller, so they skip the value filter that
     * protects shared cells. A long order number or a UUID is a normal key.
     */
    private static String keyValue(Object value) {
        if (!(value instanceof String || value instanceof Number || value instanceof Boolean)) {
            return null;
        }
        String text = value.toString();
        return text.isEmpty() || text.length() > MAX_VALUE_LENGTH ? null : text;
    }

    private static Map<String, Map<String, String>> rowsByKey(ResultSnapshot snapshot, String key) {
        int keyIndex = -1;
        int matches = 0;
        for (int index = 0; index < snapshot.names().size(); index++) {
            if (snapshot.names().get(index).equalsIgnoreCase(key)) {
                keyIndex = index;
                matches++;
            }
        }
        if (matches != 1 || privateField(key)) throw new McpFailure("请指定唯一且可比较的键列。");
        var rows = new java.util.HashMap<String, Map<String, String>>();
        for (var row : snapshot.rows()) {
            String rowKey = keyValue(row.get(keyIndex));
            if (rowKey == null || rows.containsKey(rowKey)) throw new McpFailure("键值为空或存在重复值。");
            var values = new java.util.HashMap<String, String>();
            for (int index = 0; index < snapshot.names().size(); index++) {
                if (index != keyIndex && !privateField(snapshot.names().get(index))
                    && !privateField(snapshot.labels().get(index))) {
                    String value = allowedScalar(row.get(index));
                    if (value != null) values.put(snapshot.names().get(index), value);
                }
            }
            rows.put(rowKey, values);
        }
        return rows;
    }

    Object export(com.google.gson.JsonObject args) {
        var value = args.get("columns");
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().isEmpty() || value.getAsJsonArray().size() > 30)
            throw new McpFailure("请选择 1 至 30 个导出列序号（从 1 起）。");
        var indexes = new java.util.LinkedHashSet<Integer>();
        for (var item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isNumber()) throw new McpFailure("列序号必须为整数。");
            try { indexes.add(item.getAsBigDecimal().intValueExact() - 1); }
            catch (ArithmeticException error) { throw new McpFailure("列序号必须为整数。"); }
        }
        var captured = Display.getDefault().syncCall(() -> {
            var controller = requireResult(approvedEditor());
            var model = controller.getModel();
            if (model.isDirty() || model.getRowCount() > 5000) throw new McpFailure("请选择无未保存改动且不超过 5000 行的结果。");
            var columns = model.getVisibleAttributes();
            if (indexes.stream().anyMatch(i -> i < 0 || i >= columns.size()
                    || privateField(columns.get(i).getName()) || privateField(columns.get(i).getLabel()))) {
                throw new McpFailure("有无效或受保护的列，导出未创建。");
            }
            var selected = indexes.stream().map(columns::get).toList();
            var headers = selected.stream().map(c -> c.getLabel()).toList();
            var rows = new ArrayList<List<Object>>();
            for (var row : model.getAllRows()) {
                var values = new ArrayList<Object>(selected.size());
                for (var attribute : selected) {
                    values.add(boundedValue(model.getCellValue(attribute, row)));
                }
                rows.add(values);
            }
            return new ExportSnapshot(headers, rows);
        });
        StringBuilder csv = new StringBuilder("\ufeff");
        long bytes = 3;
        String header = captured.headers().stream().map(WorkbenchTools::csvCell)
            .collect(java.util.stream.Collectors.joining(",")) + "\r\n";
        bytes += utf8Size(header);
        csv.append(header);
        for (var row : captured.rows()) {
            String line = row.stream().map(cell -> csvCell(allowedScalar(cell)))
                .collect(java.util.stream.Collectors.joining(",")) + "\r\n";
            bytes += utf8Size(line);
            if (bytes > MAX_EXPORT_BYTES) throw new McpFailure("导出结果超过大小限制。");
            csv.append(line);
        }
        return saveExport(csv.toString(), captured.rows().size(), captured.headers().size());
    }

    private Map<String, Object> saveExport(String csv, int rows, int columns) {
        ensureRunning();
        var directory = java.nio.file.Path.of(System.getProperty("user.home"), "Downloads");
        String base = "query-result-" + java.time.LocalDateTime.now().format(
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        try {
            String name = writeExport(directory, base, csv);
            exportState = Map.of("state", "saved", "filename", name, "rows", rows, "columns", columns);
            return exportState;
        } catch (java.io.IOException error) {
            exportState = Map.of("state", "failed");
            throw new McpFailure("无法在下载目录创建 CSV。");
        }
    }

    static String writeExport(java.nio.file.Path directory, String base, String csv) throws java.io.IOException {
        for (int index = 0; index < 1000; index++) {
            String name = base + (index == 0 ? "" : "-" + index) + ".csv";
            if (!validCsvName(name)) throw new java.io.IOException("Invalid CSV filename");
            try {
                java.nio.file.Files.writeString(directory.resolve(name), csv, java.nio.file.StandardOpenOption.CREATE_NEW);
                return name;
            } catch (java.nio.file.FileAlreadyExistsException ignored) {
                // A concurrent export already reserved this name.
            }
        }
        throw new java.io.IOException("Unable to reserve a CSV filename");
    }

    static boolean validCsvName(String value) {
        return value != null && value.length() >= 5 && value.length() <= 120
            && value.equals(value.strip()) && value.toLowerCase(java.util.Locale.ROOT).endsWith(".csv")
            && !value.startsWith(".") && value.indexOf('/') < 0 && value.indexOf('\\') < 0
            && value.indexOf(':') < 0 && value.codePoints().noneMatch(Character::isISOControl);
    }

    Object exportStatus() { return exportState; }

    /** UTF-8 length without allocating an encoder, so the limit matches the file that is written. */
    private static int utf8Size(String text) {
        int size = 0;
        for (int index = 0; index < text.length(); index++) {
            char value = text.charAt(index);
            if (value < 0x80) {
                size += 1;
            } else if (value < 0x800) {
                size += 2;
            } else if (Character.isHighSurrogate(value) && index + 1 < text.length()
                && Character.isLowSurrogate(text.charAt(index + 1))) {
                size += 4;
                index++;
            } else {
                size += 3;
            }
        }
        return size;
    }

    private static String csvCell(String value) {
        if (value == null) return "\"\"";
        String text = value.stripLeading();
        if (!text.isEmpty() && "=+-@".indexOf(text.charAt(0)) >= 0) value = "'" + value;
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static IResultSetController requireResult(SQLEditor editor) {
        var controller = editor.getResultSetController();
        if (controller == null || controller.getModel().getVisibleAttributeCount() == 0) {
            throw new McpFailure("当前 SQL 标签页没有已加载的查询结果。");
        }
        return controller;
    }
}
