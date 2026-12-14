package io.github.dhandil.dbeaver.mcp;

import java.nio.file.Path;
import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTError;
import org.eclipse.swt.browser.Browser;
import org.eclipse.swt.browser.LocationAdapter;
import org.eclipse.swt.browser.LocationEvent;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Label;
import org.eclipse.ui.part.ViewPart;

public final class TerminalView extends ViewPart {
    static final String ID = "io.github.dhandil.dbeaver.mcp.terminalView";
    private final TerminalBridge bridge = new TerminalBridge();
    private Browser browser;

    @Override
    public void createPartControl(Composite parent) {
        var area = new Composite(parent, SWT.NONE);
        area.setLayout(new FillLayout());
        area.addDisposeListener(event -> bridge.close());
        try {
            TerminalBridge.checkService();
            browser = new Browser(area, SWT.NONE);
        } catch (McpFailure error) {
            showError(area, error.getMessage());
            return;
        } catch (SWTError error) {
            showError(area, "无法创建内置浏览器，请检查系统 WebKit 组件。");
            return;
        }
        browser.addOpenWindowListener(event -> event.required = true);
        var display = area.getDisplay();
        Thread.ofPlatform().name("DBeaver Codex Terminal").daemon().start(() -> {
            try {
                bridge.run(Path.of(System.getProperty("user.home")), url -> display.asyncExec(() -> {
                    if (area.isDisposed() || browser.isDisposed()) return;
                    browser.addLocationListener(new LocationAdapter() {
                        @Override
                        public void changing(LocationEvent event) {
                            event.doit = url.equals(event.location);
                        }
                    });
                    if (!browser.setUrl(url)) showError(area, "终端页面加载失败，请重新打开终端。");
                }));
            } catch (McpFailure error) {
                if (!display.isDisposed()) display.asyncExec(() -> showError(area, error.getMessage()));
            }
        });
    }

    private void showError(Composite area, String message) {
        if (area.isDisposed()) return;
        bridge.close();
        if (browser != null && !browser.isDisposed()) browser.dispose();
        new Label(area, SWT.WRAP).setText(message);
        area.layout();
    }

    @Override
    public void setFocus() {
        if (browser != null && !browser.isDisposed()) browser.setFocus();
    }

    @Override
    public void dispose() {
        bridge.close();
        super.dispose();
    }
}
