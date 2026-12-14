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
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.*;
import org.eclipse.ui.part.ViewPart;

public final class AssistantView extends ViewPart {
    static final String ID = "io.github.dhandil.dbeaver.mcp.assistantView";
    private final ConcurrentLinkedQueue<JsonObject> inbox = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private Browser browser;
    private Display display;
    private CodexChat chat;
    private volatile int generation;

    @Override
    public void createPartControl(Composite parent) {
        var area = new Composite(parent, SWT.NONE);
        area.setLayout(new FillLayout());
        display = area.getDisplay();
        try (var input = AssistantView.class.getResourceAsStream("/assistant/index.html")) {
            if (input == null) throw new IOException();
            String page = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            browser = new Browser(area, SWT.NONE);
            browser.addDisposeListener(event -> disconnect());
            browser.addOpenWindowListener(event -> event.required = true);
            browser.addLocationListener(new LocationAdapter() {
                @Override public void changing(LocationEvent event) {
                    event.doit = "about:blank".equals(event.location);
                }
            });
            new BrowserFunction(browser, "dbeaverChat") {
                @Override public Object function(Object[] args) {
                    if (args.length != 1 || !(args[0] instanceof String data) || data.length() > 1000000) return false;
                    try {
                        var req = JsonParser.parseString(data).getAsJsonObject();
                        String op = CodexRpc.text(req, "op");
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
