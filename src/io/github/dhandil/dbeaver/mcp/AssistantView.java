package io.github.dhandil.dbeaver.mcp;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTError;
import org.eclipse.swt.browser.*;
import org.eclipse.swt.dnd.*;
import org.eclipse.swt.layout.*;
import java.util.List;
import static io.github.dhandil.dbeaver.mcp.CodexRpc.*;
import org.eclipse.swt.widgets.*;
import org.eclipse.ui.part.ViewPart;

public final class AssistantView extends ViewPart {
    static final String ID = "io.github.dhandil.dbeaver.mcp.assistantView";
    private final ConcurrentLinkedQueue<JsonObject> inbox = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final Attachments contexts = new Attachments();
    private final java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor(
        Thread.ofVirtual().name("assistant-context").factory());
    private final java.util.ArrayList<Attachments.Task> opening = new java.util.ArrayList<>();
    private Browser browser;
    private Display display;
    private CodexChat chat;
    private volatile int generation;

    @Override
    public void createPartControl(Composite parent) {
        var area = new Composite(parent, SWT.NONE);
        var layout = new GridLayout(1,false);
        layout.marginWidth=layout.marginHeight=layout.verticalSpacing=0;
        area.setLayout(layout);
        display = area.getDisplay();
        if (McpPlugin.instance()!=null) McpPlugin.instance().onAssistantOpen();
        try (var input = AssistantView.class.getResourceAsStream("/assistant/index.html")) {
            if (input == null) throw new IOException();
            String page = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            browser = new Browser(area, SWT.NONE);
            browser.setLayoutData(new GridData(SWT.FILL,SWT.FILL,true,true));
            browser.addDisposeListener(event -> {worker.shutdownNow();disconnect();});
            browser.addOpenWindowListener(event -> event.required = true);
            browser.addLocationListener(new LocationAdapter() {
                @Override public void changing(LocationEvent event) {
                    event.doit = "about:blank".equals(event.location);
                }
            });
            new BrowserFunction(browser, "dbeaverChat") {
                @Override public Object function(Object[] args) {
                    if (args.length != 1 || !(args[0] instanceof String data) || data.length() > 12000000) return false;
                    try {
                        var req = JsonParser.parseString(data).getAsJsonObject();
                        String op = CodexRpc.text(req, "op");
                        if ("library".equals(op)) {
                            String name = text(req, "name");
                            if (!"echarts".equals(name) && !"mermaid".equals(name)) return false;
                            try (var asset = AssistantView.class.getResourceAsStream("/assistant/" + name + ".js")) {
                                return asset == null ? false : new String(asset.readAllBytes(), StandardCharsets.UTF_8);
                            } catch (IOException ignored) { return false; }
                        }
                        if ("saveChart".equals(op)) {
                            String image=text(req,"value");
                            if(!image.matches("data:image/(png|svg\\+xml);base64,[a-zA-Z0-9+/=]+")) return false;
                            worker.execute(()->save(image));
                            return true;
                        }
                        if ("chart".equals(op)) {
                            try { return new Gson().toJson(contexts.chart(text(req,"id"))); }
                            catch(McpFailure ex){return "";}
                        }
                        if ("valid".equals(op)) return contexts.valid(text(req,"key"));
                        if ("paste".equals(op)) {
                            try {
                                var editor = WorkbenchTools.currentEditor();
                                var plugin = McpPlugin.instance();
                                var sources = plugin.contextSources();
                                var db = editor == null && sources.size()==1 ? sources.getFirst()
                                    : plugin.contextSource(editor==null ? null : editor.getDataSourceContainer());
                                String sql = Attachments.cleanSql(text(req,"sql"));
                                attach(List.of(Attachments.text(db,"已粘贴 SQL · "+sql.lines().count()+" 行",sql)));
                            } catch(Exception ex) { problem(ex); }
                            return true;
                        }
                        if ("navigate".equals(op)) {
                            var db = source(req);
                            worker.execute(()->{
                                try {
                                    Attachments.check(db);
                                    if(req.has("sql")) db.call("open_sql_draft",object("sql",text(req,"sql").strip().replaceFirst(";$","")));
                                    else db.call("open_table",object("schema",Attachments.name(text(req,"schema")),
                                        "table",Attachments.name(text(req,"table"))));
                                } catch(Exception ex) { problem(ex); }
                            });
                            return true;
                        }
                        if ("lookup".equals(op)) {
                            lookup(req);
                            return true;
                        }
                        if ("discard".equals(op)) {
                            contexts.discard(text(req,"key"));
                            return true;
                        }
                        if ("send".equals(op)) {
                            try { contexts.prepare(req); }
                            catch(McpFailure ex) {
                                enqueue(generation,object("seq",req.get("seq"),"error",ex.getMessage()));
                                return true;
                            }
                        }
                        if ("copy".equals(op)) {
                            var clipboard = new Clipboard(display);
                            try {
                                clipboard.setContents(new Object[]{CodexRpc.text(req, "value")},
                                    new Transfer[]{TextTransfer.getInstance()});
                            } finally { clipboard.dispose(); }
                            return true;
                        }
                        if ("init".equals(op)) {
                            disconnect();
                            int current = generation;
                            var dir = Path.of(System.getProperty("user.home"), ".dbeaver-readonly-mcp", "assistant");
                            chat = new CodexChat(dir, msg -> enqueue(current, msg));
                            chat.bind(contexts);
                            if(!opening.isEmpty()) {
                                attach(List.copyOf(opening));
                                opening.clear();
                            }
                        }
                        if (chat == null) return false;
                        chat.submit(req);
                        return true;
                    } catch (RuntimeException | SWTError ignored) {
                        return false;
                    }
                }
            };
            if (!browser.setText(page, false)) throw new IOException();
        } catch (IOException | SWTError error) {
            if (browser != null && !browser.isDisposed()) browser.dispose();
            new Label(area, SWT.WRAP).setText("无法加载助手，请检查系统 WebKit 和插件资源。");
        }
    }

    private void problem(Exception ex) {
        enqueue(generation,object("event","notice","error",ex instanceof McpFailure?ex.getMessage():"无法添加，请检查所选内容、连接和权限。"));
    }

    void attach(List<Attachments.Task> tasks) {
        if(chat==null) {
            if(opening.size()+tasks.size()>12) throw new McpFailure("最多添加 12 个附件。");
            opening.addAll(tasks);
            return;
        }
        worker.execute(()->{
            try {
                var result=new JsonArray();
                for(var task:tasks) {
                    Attachments.check(task.db());
                    result.add(contexts.add(task.load().call()));
                }
                enqueue(generation,object("event","attachments","items",result));
            } catch(Exception ex){problem(ex);}
        });
    }

    private DatabaseTools source(JsonObject req) {
        return McpPlugin.instance().contextSources().stream().filter(db->db.contextId.equals(text(req,"source")))
            .findFirst().orElseThrow(()->new McpFailure("请重新选择授权连接。"));
    }

    private void lookup(JsonObject req) {
        worker.execute(()->{
            try {
                var rows=new JsonArray();
                for(var db:McpPlugin.instance().contextSources())
                    rows.add(object("id",db.contextId,"label",db.connectionName()));
                enqueue(generation,object("seq",req.get("seq"),"result",rows));
            } catch(Exception ex){enqueue(generation,object("seq",req.get("seq"),"error","请检查连接、模式大小写和搜索词。"));}
        });
    }

    private void save(String image) {
        try {
            boolean png=image.startsWith("data:image/png;");
            byte[] bytes=java.util.Base64.getDecoder().decode(image.substring(image.indexOf(',')+1));
            var downloads=Path.of(System.getProperty("user.home"),"Downloads");
            var file=java.nio.file.Files.createTempFile(downloads,"DBeaver-chart-",png?".png":".svg");
            java.nio.file.Files.write(file,bytes);
            enqueue(generation,object("event","notice","error","图表已保存到下载目录 · "+file.getFileName()));
        } catch(Exception ex){problem(new McpFailure("无法保存图表，请检查下载目录权限。"));}
    }

    private void enqueue(int current, JsonObject message) {
        if (generation != current || display.isDisposed()) return;
        message.addProperty("generation", current);
        inbox.add(message);
        if (scheduled.compareAndSet(false, true)) display.asyncExec(this::flush);
    }

    private void flush() {
        scheduled.set(false);
        if (browser.isDisposed()) return;
        var batch = new JsonArray();
        JsonObject next;
        while ((next = inbox.poll()) != null) {
            if (next.get("generation").getAsInt() == generation) batch.add(next);
        }
        if (!batch.isEmpty()) browser.execute("window.receiveChat(" + batch + ");");
    }

    private void disconnect() {
        generation++;
        if (chat != null) chat.close();
        chat = null;
        inbox.clear();
    }

    @Override public void setFocus() {
        if (browser != null && !browser.isDisposed()) browser.setFocus();
    }

    @Override public void dispose() {
        disconnect();
        super.dispose();
    }
}
