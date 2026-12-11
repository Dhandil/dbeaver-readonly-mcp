package io.github.dhandil.dbeaver.mcp;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.IStartup;
import org.eclipse.ui.plugin.AbstractUIPlugin;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.runtime.DBWorkbench;
import org.osgi.framework.BundleContext;
import org.osgi.service.prefs.BackingStoreException;
import org.osgi.service.prefs.Preferences;

public final class McpPlugin extends AbstractUIPlugin {
    private static final String ID = "io.github.dhandil.dbeaver.readonlymcp";
    private static final String PROJECT = "approvedProject";
    private static final String CONNECTION = "approvedConnection";
    private static final String ENABLED = "enabled";

    private static volatile McpPlugin instance;
    private final AuditLog audit = new AuditLog();
    private volatile Map<String, DatabaseTools> tools = Map.of();
    private SocketServer server;
    private String startupProblem = "";
    private String approvalProblem = "";

    public McpPlugin() {
        instance = this;
    }

    static McpPlugin instance() {
        return instance;
    }

    private Preferences preferences() {
        return InstanceScope.INSTANCE.getNode(ID);
    }

    private static String key(DBPDataSourceContainer c) {
        return UUID.nameUUIDFromBytes((c.getProject().getId() + "/" + c.getId())
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    List<DBPDataSourceContainer> approvedProfiles() {
        approvalProblem = "";
        if (!DBWorkbench.isPlatformStarted()) return List.of();
        var ws = DBWorkbench.getPlatform().getWorkspace();
        var prefs = preferences();
        String saved = prefs.get("approvedProfiles", "");
        if (saved.isEmpty()) {
            var project = ws.getProjectById(prefs.get(PROJECT, ""));
            var old = project == null ? null : project.getDataSourceRegistry().getDataSource(prefs.get(CONNECTION, ""));
            return old == null ? List.of() : List.of(old);
        }
        var result = new ArrayList<DBPDataSourceContainer>();
        try {
            for (var entry : JsonParser.parseString(saved).getAsJsonArray()) {
                var pair = entry.getAsJsonArray();
                var project = ws.getProjectById(pair.get(0).getAsString());
                var profile = project == null ? null : project.getDataSourceRegistry().getDataSource(pair.get(1).getAsString());
                if (profile != null) result.add(profile);
            }
        } catch (RuntimeException broken) {
            // A damaged preference must not break the status window or the start command.
            approvalProblem = "已保存的连接授权无法解析，请重新打开「管理 MCP 连接授权」。";
            return List.of();
        }
        return List.copyOf(result);
    }

    synchronized void authorize(List<DBPDataSourceContainer> selected) throws IOException {
        var ids = new com.google.gson.JsonArray();
        for (var profile : selected) {
            new DatabaseTools(profile, audit);
            var pair = new com.google.gson.JsonArray();
            pair.add(profile.getProject().getId());
            pair.add(profile.getId());
            ids.add(pair);
        }
        boolean enabled = server != null;
        stopServer();
        preferences().put("approvedProfiles", ids.toString());
        preferences().remove(PROJECT);
        preferences().remove(CONNECTION);
        persistEnabled(enabled && !selected.isEmpty());
        if (enabled) audit.clear();
        if (enabled && !selected.isEmpty()) startServer(selected);
    }

    synchronized void toggle() throws IOException {
        if (server != null) {
            stopServer();
            persistEnabled(false);
            startupProblem = "";
        } else {
            migrateApproved();
            var profiles = approvedProfiles();
            if (profiles.isEmpty()) throw new McpFailure("请先在「管理 MCP 连接授权」中勾选达梦连接。");
            startServer(profiles);
            try {
                persistEnabled(true);
            } catch (IOException failure) {
                stopServer();
                throw failure;
            }
        }
    }

    private Object route(Map<String, DatabaseTools> current, String tool, JsonObject arguments) throws org.jkiss.dbeaver.DBException, java.sql.SQLException {
        if (tools != current) throw new McpFailure("本次调用所属的服务已停止。");
        if ("get_call_log".equals(tool)) return audit.snapshot();
        if ("list_connections".equals(tool) || "get_service_status".equals(tool)) {
            var connections = current.entrySet().stream().map(entry -> Map.of(
                "connection_id", entry.getKey(), "name", entry.getValue().connectionName(), "database", "DM8",
                "connected", entry.getValue().connected(), "connecting", entry.getValue().container.isConnecting())).toList();
            return "list_connections".equals(tool) ? connections : Map.of("running", true, "connections", connections);
        }
        var selected = arguments.has("connection_id")
            ? current.get(DatabaseTools.requiredText(arguments, "connection_id", 80))
            : current.size() == 1 ? current.values().iterator().next() : null;
        if (selected == null) throw new McpFailure("请用 list_connections 中已授权的 connection_id 指定连接。");
        Object result = selected.call(tool, arguments);
        if (tools != current) throw new McpFailure("连接授权已变更，本次结果不返回。");
        return result;
    }

    private void persistEnabled(boolean enabled) throws IOException {
        Preferences prefs = preferences();
        prefs.putBoolean(ENABLED, enabled);
        try {
            prefs.flush();
        } catch (BackingStoreException error) {
            throw new IOException("无法保存只读 MCP 设置。", error);
        }
    }

    /** Rewrites the single-connection preference into the current list form, once. */
    private void migrateApproved() {
        var prefs = preferences();
        if (!prefs.get("approvedProfiles", "").isEmpty() || prefs.get(PROJECT, "").isEmpty()) {
            return;
        }
        var ids = new com.google.gson.JsonArray();
        for (var profile : approvedProfiles()) {
            var pair = new com.google.gson.JsonArray();
            pair.add(profile.getProject().getId());
            pair.add(profile.getId());
            ids.add(pair);
        }
        prefs.put("approvedProfiles", ids.toString());
        prefs.remove(PROJECT);
        prefs.remove(CONNECTION);
        try {
            prefs.flush();
        } catch (BackingStoreException error) {
            // The old form still resolves, so a failed rewrite is not worth reporting.
        }
    }

    private void startServer(List<DBPDataSourceContainer> selected) throws IOException {
        if (server != null) {
            if (server.alive()) {
                return;
            }
            // The worker died on a fatal error; release its socket and lock before restarting.
            stopServer();
        }
        var candidates = new LinkedHashMap<String, DatabaseTools>();
        for (var profile : selected) candidates.put(key(profile), new DatabaseTools(profile, audit));
        String directory = System.getenv("DBEAVER_READONLY_MCP_DIR");
        Path path = directory == null || directory.isBlank()
            ? Path.of(System.getProperty("user.home"), ".dbeaver-readonly-mcp") : Path.of(directory);
        try {
            candidates.values().forEach(DatabaseTools::start);
            var authorized = Collections.unmodifiableMap(candidates);
            tools = authorized;
            server = SocketServer.start(path.toAbsolutePath(),
                (tool, arguments) -> route(authorized, tool, arguments), audit);
            startupProblem = "";
        } catch (IOException | RuntimeException problem) {
            tools = Map.of();
            candidates.values().forEach(DatabaseTools::stop);
            throw problem;
        }
    }

    private synchronized void restore(Display display, int retries) {
        if (!preferences().getBoolean(ENABLED, false) || server != null || display.isDisposed()) {
            return;
        }
        try {
            migrateApproved();
            var profiles = approvedProfiles();
            if (!profiles.isEmpty()) {
                startServer(profiles);
            } else if (retries > 0) {
                display.timerExec(500, () -> restore(display, retries - 1));
            } else {
                startupProblem = "未找到已授权的连接，请检查当前工作区。";
            }
        } catch (IOException | RuntimeException error) {
            startupProblem = "无法恢复 MCP 服务，请检查连接授权和本机套接字。";
        }
    }

    synchronized String statusText() {
        String state = server == null ? "服务已停止" : server.alive() ? "服务运行中" : "服务异常停止，请重新启动服务";
        var profiles = server == null ? approvedProfiles() : tools.values().stream().map(t -> t.container).toList();
        for (var profile : profiles) {
            state += "\n" + profile.getName() + " | " + (profile.isConnected() ? "已连接" : profile.isConnecting() ? "连接中" : "未连接");
        }
        String note = startupProblem.isBlank() && server == null ? approvalProblem : startupProblem;
        return note.isBlank() ? state : state + "\n" + note;
    }

    AuditLog audit() { return audit; }

    synchronized DatabaseTools.Preview preview() {
        return tools.values().stream().map(DatabaseTools::preview).filter(Objects::nonNull)
            .max(Comparator.comparing(DatabaseTools.Preview::time)).orElse(null);
    }

    void share(Shell shell) {
        var current = WorkbenchTools.currentEditor();
        var active = current == null || current.getDataSourceContainer() == null ? null : tools.get(key(current.getDataSourceContainer()));
        if (active == null) throw new McpFailure("请打开已授权连接的结果页。");
        active.shareResult(shell);
    }

    private void stopServer() throws IOException {
        if (server == null) {
            return;
        }
        var previous = tools;
        tools = Map.of();
        previous.values().forEach(DatabaseTools::stop);
        try {
            server.close();
        } finally {

            server = null;
        }
    }

    @Override
    public synchronized void stop(BundleContext context) throws Exception {
        try {
            stopServer();
        } finally {
            instance = null;
            super.stop(context);
        }
    }

    public static final class Startup implements IStartup {
        @Override
        public void earlyStartup() {
            Display display = Display.getDefault();
            display.asyncExec(() -> {
                var plugin = instance();
                if (plugin != null) {
                    plugin.restore(display, 40);
                }
            });
        }
    }
}
