package io.github.dhandil.dbeaver.mcp;

import java.io.IOException;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.viewers.LabelProvider;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.dialogs.ListSelectionDialog;
import org.eclipse.jface.viewers.ArrayContentProvider;
import org.eclipse.ui.handlers.HandlerUtil;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.app.DBPProject;
import org.jkiss.dbeaver.runtime.DBWorkbench;

public final class McpCommands {
    private static final String TITLE = "DBeaver 只读 MCP";

    private static McpPlugin activePlugin(Shell shell) {
        var plugin = McpPlugin.instance();
        if (plugin == null) {
            MessageDialog.openInformation(shell, TITLE, "只读 MCP 插件未启动。");
        }
        return plugin;
    }

    public static final class Authorize extends AbstractHandler {
        @Override
        public Object execute(ExecutionEvent event) {
            Shell shell = HandlerUtil.getActiveShell(event);
            var plugin = activePlugin(shell);
            if (plugin == null) return null;
            var eligible = DBWorkbench.getPlatform().getWorkspace().getVisibleProjects().stream()
                .filter(DBPProject::isRegistryLoaded)
                .flatMap(project -> project.getDataSourceRegistry().getDataSources().stream())
                .filter(DatabaseTools::available)
                .toArray(DBPDataSourceContainer[]::new);
            if (eligible.length == 0) {
                MessageDialog.openInformation(shell, TITLE, "当前工作区没有达梦连接。");
                return null;
            }
            var dialog = new ListSelectionDialog(shell, eligible, ArrayContentProvider.getInstance(), new LabelProvider() {
                @Override
                public String getText(Object element) {
                    var connection = (DBPDataSourceContainer) element;
                    return connection.getName() + "  (" + connection.getProject().getName() + ")";
                }
            }, "勾选允许 Agent 使用的达梦只读连接，取消勾选即可撤销。");
            dialog.setTitle("管理 MCP 连接授权");
            dialog.setInitialElementSelections(plugin.approvedProfiles());
            if (dialog.open() == Dialog.OK) {
                try {
                    var chosen = dialog.getResult();
                    var selected = chosen == null ? java.util.List.<DBPDataSourceContainer>of()
                        : java.util.Arrays.stream(chosen).map(DBPDataSourceContainer.class::cast).toList();
                    plugin.authorize(selected);
                    MessageDialog.openInformation(shell, TITLE, plugin.statusText());
                } catch (IOException | McpFailure error) {
                    MessageDialog.openError(shell, TITLE, error.getMessage());
                }
            }
            return null;
        }
    }

    public static final class Start extends AbstractHandler {
        @Override
        public Object execute(ExecutionEvent event) {
            var shell = HandlerUtil.getActiveShell(event);
            var plugin = activePlugin(shell);
            if (plugin == null) return null;
            try {
                plugin.toggle();
                MessageDialog.openInformation(shell, TITLE, plugin.statusText());
            } catch (IOException | McpFailure error) {
                MessageDialog.openError(shell, TITLE, error.getMessage());
            }
            return null;
        }
    }

    public static final class Assistant extends AbstractHandler {
        @Override
        public Object execute(ExecutionEvent event) {
            var window = HandlerUtil.getActiveWorkbenchWindow(event);
            if (window == null || window.getActivePage() == null) return null;
            try {
                window.getActivePage().showView(AssistantView.ID);
            } catch (org.eclipse.ui.PartInitException error) {
                MessageDialog.openError(window.getShell(), TITLE, "无法打开 Codex 助手视图。");
            }
            return null;
        }
    }

    public static final class Terminal extends AbstractHandler {
        @Override
        public Object execute(ExecutionEvent event) {
            var window = HandlerUtil.getActiveWorkbenchWindow(event);
            if (window == null || window.getActivePage() == null) return null;
            try {
                TerminalBridge.checkService();
                window.getActivePage().showView(TerminalView.ID);
            } catch (McpFailure error) {
                MessageDialog.openInformation(window.getShell(), TITLE, error.getMessage());
            } catch (org.eclipse.ui.PartInitException error) {
                MessageDialog.openError(window.getShell(), TITLE, "无法打开 Codex 终端视图。");
            }
            return null;
        }
    }

    public static final class Share extends AbstractHandler {
        @Override
        public Object execute(ExecutionEvent event) {
            var shell = HandlerUtil.getActiveShell(event);
            var plugin = activePlugin(shell);
            if (plugin == null) return null;
            try {
                plugin.share(shell);
            } catch (McpFailure error) {
                MessageDialog.openInformation(shell, TITLE, error.getMessage());
            }
            return null;
        }
    }

    public static final class State extends AbstractHandler {
        @Override
        public Object execute(ExecutionEvent event) {
            new StatusDialog(HandlerUtil.getActiveShell(event)).open();
            return null;
        }
    }

    private static final class StatusDialog extends Dialog {
        private final DateTimeFormatter timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

        StatusDialog(Shell shell) {
            super(shell);
            setShellStyle(getShellStyle() | SWT.RESIZE);
        }

        @Override
        protected void configureShell(Shell shell) {
            super.configureShell(shell);
            shell.setText("只读 MCP 状态和调用日志");
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            var status = new Label(area, SWT.WRAP);
            status.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
            var table = new Table(area, SWT.BORDER | SWT.FULL_SELECTION | SWT.V_SCROLL | SWT.H_SCROLL);
            table.setHeaderVisible(true);
            table.setLinesVisible(true);
            var layout = new GridData(SWT.FILL, SWT.FILL, true, true);
            layout.widthHint = 920;
            layout.heightHint = 270;
            table.setLayoutData(layout);
            String[] headers = {"时间", "工具", "结果", "耗时", "请求 B", "响应 B", "估算 Token", "缓存", "数据库 ms", "历史重复"};
            int[] widths = {82, 185, 62, 85, 72, 72, 100, 60, 95, 80};
            for (int i = 0; i < headers.length; i++) {
                var column = new TableColumn(table, SWT.LEFT);
                column.setText(headers[i]);
                column.setWidth(widths[i]);
            }
            var display = area.getDisplay();
            Runnable refresh = new Runnable() {
                private java.util.List<AuditLog.Entry> rendered;

                @Override
                public void run() {
                    if (area.isDisposed()) {
                        return;
                    }
                    var plugin = McpPlugin.instance();
                    if (plugin == null) {
                        status.setText("只读 MCP 插件未启动。");
                        return;
                    }
                    var snapshot = plugin.audit().snapshot();
                    long failures = snapshot.stream().filter(row -> !row.success()).count();
                    status.setText(plugin.statusText() + (snapshot.isEmpty() ? "" :
                        String.format("%n最近 %d 次调用，失败 %d 次（%.1f%%）", snapshot.size(), failures, 100.0 * failures / snapshot.size())));
                    if (!snapshot.equals(rendered)) {
                        table.removeAll();
                        for (var row : snapshot) {
                            new TableItem(table, SWT.NONE).setText(new String[]{
                                timeFormat.format(java.time.Instant.parse(row.time())), row.tool(),
                                row.success() ? "成功" : "失败", row.elapsedMs() + " 毫秒", ""+row.inputBytes(), ""+row.outputBytes(),
                                ""+row.estimatedTokens(), row.cacheHit()?"命中":"—", ""+row.databaseMs(), ""+row.duplicates()});
                        }
                        rendered = snapshot;
                    }
                    display.timerExec(750, this);
                }
            };
            refresh.run();
            return area;
        }

        @Override
        protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent, OK, "关闭", true);
        }
    }

    public static final class LastResult extends AbstractHandler {
        @Override
        public Object execute(ExecutionEvent event) {
            Shell shell = HandlerUtil.getActiveShell(event);
            var plugin = activePlugin(shell);
            if (plugin == null) return null;
            DatabaseTools.Preview preview = plugin.preview();
            if (preview == null) {
                MessageDialog.openInformation(shell, TITLE, "当前没有可查看的 MCP 查询结果。");
            } else {
                new ResultDialog(shell, preview).open();
            }
            return null;
        }
    }

    private static final class ResultDialog extends Dialog {
        private final DatabaseTools.Preview preview;

        ResultDialog(Shell shell, DatabaseTools.Preview preview) {
            super(shell);
            this.preview = preview;
            setShellStyle(getShellStyle() | SWT.RESIZE);
        }

        @Override
        protected void configureShell(Shell shell) {
            super.configureShell(shell);
            shell.setText("最近一次 MCP 查询");
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            var result = preview.results();
            String time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(ZoneId.systemDefault()).format(preview.time());
            Label label = new Label(area, SWT.NONE);
            label.setText(preview.connection() + "  |  " + time + "  |  " + result.rows().size() + " 行"
                + (result.truncated() ? "（部分结果）" : ""));

            Text sql = new Text(area, SWT.MULTI | SWT.READ_ONLY | SWT.BORDER | SWT.H_SCROLL | SWT.V_SCROLL);
            sql.setText(preview.sql());
            var sqlLayout = new GridData(SWT.FILL, SWT.FILL, true, false);
            sqlLayout.heightHint = 85;
            sql.setLayoutData(sqlLayout);

            Table table = new Table(area, SWT.BORDER | SWT.FULL_SELECTION | SWT.H_SCROLL | SWT.V_SCROLL);
            table.setHeaderVisible(true);
            table.setLinesVisible(true);
            var tableLayout = new GridData(SWT.FILL, SWT.FILL, true, true);
            tableLayout.widthHint = 760;
            tableLayout.heightHint = 300;
            table.setLayoutData(tableLayout);
            for (String name : result.columns()) {
                new TableColumn(table, SWT.LEFT).setText(name);
            }
            for (var row : result.rows()) {
                var item = new TableItem(table, SWT.NONE);
                item.setText(row.stream().map(value -> value == null ? "(NULL)" : value).toArray(String[]::new));
            }
            for (TableColumn column : table.getColumns()) {
                column.pack();
                column.setWidth(Math.max(95, Math.min(360, column.getWidth())));
            }
            return area;
        }

        @Override
        protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent, OK, "关闭", true);
        }
    }
}

