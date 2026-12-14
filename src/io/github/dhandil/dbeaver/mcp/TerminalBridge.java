package io.github.dhandil.dbeaver.mcp;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** One private resource directory, child process and shell per terminal view. */
final class TerminalBridge implements AutoCloseable {
    private static final List<String> FILES = List.of("pty_bridge.py", "web/index.html",
        "web/terminal.js", "web/xterm.js", "web/xterm.css", "web/addon-fit.js");
    private volatile Process child;
    private volatile boolean closed;
    private volatile boolean ready;

    static void checkService() {
        String directory = System.getenv("DBEAVER_READONLY_MCP_DIR");
        Path root = directory == null || directory.isBlank()
            ? Path.of(System.getProperty("user.home"), ".dbeaver-readonly-mcp") : Path.of(directory);
        try {
            Path socket = root.resolve("mcp.sock");
            int mode = (int) Files.getAttribute(socket, "unix:mode", LinkOption.NOFOLLOW_LINKS);
            if ((mode & 0170000) == 0140000) {
                // A stale socket can survive a crash. Do not send a tool request or wait on the UI thread.
                try (var probe = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                    probe.configureBlocking(false);
                    if (probe.connect(UnixDomainSocketAddress.of(socket)) || probe.finishConnect()) return;
                }
            }
        } catch (IOException ignored) {
            // Missing or inaccessible local service.
        }
        throw new McpFailure("未检测到只读 MCP 服务。请先在「只读 MCP」菜单中授权连接并启动服务。");
    }

    // Called off the SWT thread. Closing before or during startup is safe.
    void run(Path cwd, Consumer<String> navigate) {
        Path dir = null;
        try {
            if (!Files.isExecutable(Path.of("/usr/bin/python3")) || !Files.isExecutable(Path.of("/bin/zsh"))) {
                throw new McpFailure("请检查系统 Python 3 和 zsh 是否已安装。");
            }
            dir = Files.createTempDirectory("dbeaver-terminal-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Files.createDirectory(dir.resolve("web"));
            for (String name : FILES) {
                try (var resource = TerminalBridge.class.getResourceAsStream("/terminal/" + name)) {
                    if (resource == null) throw new McpFailure("终端资源不完整，请重新安装插件。");
                    Files.copy(resource, dir.resolve(name));
                }
            }
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            String token = HexFormat.of().formatHex(random);
            var builder = new ProcessBuilder("/usr/bin/python3", dir.resolve("pty_bridge.py").toString(),
                cwd.toAbsolutePath().toString()).directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().remove("PYTHONPATH");
            builder.environment().remove("PYTHONHOME");
            builder.environment().put("PYTHONNOUSERSITE", "1");
            if (closed) return;
            child = builder.start();
            if (closed) return;
            CompletableFuture.delayedExecutor(10, TimeUnit.SECONDS).execute(() -> {
                if (!ready) close();
            });
            // Keep stdin open as a parent-liveness signal. Never put the secret in argv or the shell environment.
            var input = child.getOutputStream();
            input.write((token + "\n").getBytes(StandardCharsets.US_ASCII));
            input.flush();
            String line = child.inputReader(StandardCharsets.US_ASCII).readLine();
            String[] parts = line == null ? new String[0] : line.split(" ");
            if (parts.length != 3 || !"READY".equals(parts[0]) || !token.equals(parts[2])
                || !parts[1].matches("[1-9][0-9]{0,4}") || Integer.parseInt(parts[1]) > 65535) {
                throw new McpFailure("终端桥未能启动，请检查系统 Python 3 和本机网络权限。");
            }
            ready = true;
            if (!closed) navigate.accept("http://127.0.0.1:" + parts[1] + "/?token=" + token);
            if (child.waitFor() != 0 && !closed) throw new McpFailure("终端桥异常退出，请重新打开终端。");
        } catch (IOException error) {
            throw new McpFailure("无法启动终端桥，请检查临时目录权限和系统 Python 3。");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            close();
            if (dir != null) {
                for (String name : FILES) remove(dir.resolve(name));
                remove(dir.resolve("web"));
                remove(dir);
            }
        }
    }

    private static void remove(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            path.toFile().deleteOnExit();
        }
    }

    @Override
    public void close() {
        closed = true;
        var process = child;
        if (process != null && process.isAlive()) {
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                process.destroy();
            }
            process.onExit().orTimeout(3, TimeUnit.SECONDS).exceptionally(error -> process.destroyForcibly());
        }
    }
}
