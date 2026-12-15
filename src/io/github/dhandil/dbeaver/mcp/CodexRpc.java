package io.github.dhandil.dbeaver.mcp;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Private stdio transport. No prompt, terminal output or account information goes to a log. */
final class CodexRpc implements AutoCloseable {
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private final AtomicInteger sequence = new AtomicInteger();
    private final Map<Integer, CompletableFuture<JsonObject>> requests = new ConcurrentHashMap<>();
    private final Consumer<JsonObject> events;
    final String owner = UUID.randomUUID().toString();
    private volatile Process process;
    private volatile boolean closed;
    private BufferedWriter writer;

    CodexRpc(Consumer<JsonObject> events) {
        this.events = events;
    }

    static JsonObject object(Object... pairs) {
        var obj = new JsonObject();
        for (int n = 0; n < pairs.length; n += 2) obj.add((String) pairs[n], JSON.toJsonTree(pairs[n+1]));
        return obj;
    }

    static String text(JsonObject obj, String key) {
        return obj != null && obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsString() : "";
    }

    private static ProcessBuilder command(Path dir, List<String> args) {
        var builder = new ProcessBuilder(args).directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.put("PATH", "/opt/homebrew/bin:/usr/local/bin:" + env.getOrDefault("PATH", "/usr/bin:/bin"));
        env.remove("CODEX_THREAD_ID");
        return builder;
    }

    void start(Path dir) throws IOException {
        String codex = List.of("/opt/homebrew/bin/codex", "/usr/local/bin/codex",
                System.getProperty("user.home") + "/.local/bin/codex")
            .stream().filter(path -> Files.isExecutable(Path.of(path))).findFirst()
            .orElseThrow(() -> new McpFailure("未找到 Codex CLI，请安装后重试。"));
        var args = new ArrayList<>(List.of(codex, "app-server", "--stdio", "-c", "web_search=\"disabled\""));
        for (String feature : List.of("shell_tool", "unified_exec", "multi_agent", "apps", "plugins", "hooks")) {
            args.addAll(List.of("--disable", feature));
        }
        // Scope overrides to this process. Never edit the user's Codex configuration.
        var list = command(dir, List.of(codex, "--disable", "apps", "--disable", "plugins", "mcp", "list", "--json")).start();
        process = list;
        try {
            if (closed) throw new IOException();
            list.onExit().orTimeout(12, TimeUnit.SECONDS).exceptionally(error -> list.destroyForcibly());
            var servers = JsonParser.parseReader(list.inputReader(StandardCharsets.UTF_8)).getAsJsonArray();
            if (list.waitFor() != 0) throw new IOException();
            for (var server : servers) {
                String name = text(server.getAsJsonObject(), "name");
                if ("dbeaver-readonly".equals(name)) {
                    args.addAll(List.of("-c", "mcp_servers.dbeaver-readonly.env.DBEAVER_CHAT_OWNER=\"" + owner + "\""));
                    continue;
                }
                if (!name.matches("[a-zA-Z0-9_-]+")) throw new McpFailure("无法隔离其他 MCP 服务，请检查服务名称。");
                args.addAll(List.of("-c", "mcp_servers." + name + ".enabled=false"));
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException(error);
        } finally {
            if (list.isAlive()) list.destroyForcibly();
        }
        if (closed) throw new IOException();
        process = command(dir, args).start();
        if (closed) {
            process.destroy();
            throw new IOException();
        }
        writer = process.outputWriter(StandardCharsets.UTF_8);
        Thread.ofVirtual().name("Codex stdio").start(this::read);
        call("initialize", object("clientInfo", object("name", "dbeaver_codex", "title", "DBeaver Codex", "version", "0.11.3"),
            "capabilities", object("experimentalApi", true)));
        write(object("method", "initialized"));
    }

    private void read() {
        try (var reader = process.inputReader(StandardCharsets.UTF_8)) {
            String line;
            while (!closed && (line = reader.readLine()) != null) {
                var msg = JsonParser.parseString(line).getAsJsonObject();
                if (msg.has("method")) {
                    events.accept(msg);
                } else if (msg.has("id") && msg.get("id").isJsonPrimitive()) {
                    var pending = requests.remove(msg.get("id").getAsInt());
                    if (pending != null) pending.complete(msg);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Untrusted protocol data and process errors may contain sensitive information.
        } finally {
            if (!closed) {
                close();
                events.accept(object("method", "disconnected"));
            }
        }
    }

    JsonObject call(String method, JsonObject params) {
        int id = sequence.incrementAndGet();
        var pending = new CompletableFuture<JsonObject>();
        requests.put(id, pending);
        try {
            write(object("id", id, "method", method, "params", params));
            var response = pending.get(35, TimeUnit.SECONDS);
            if (response.has("error")) throw new McpFailure("Codex 请求失败（" + method + "），请检查登录、模型和会话状态。");
            return response.get("result") instanceof JsonObject result ? result : object();
        } catch (TimeoutException timeout) {
            // These reads have no side effects. Discard late replies without losing the session.
            if ("model/list".equals(method)) throw new McpFailure("模型列表加载超时，仍可查看历史。");
            if ("thread/list".equals(method)) throw new McpFailure("历史列表加载超时，请重试。");
            close();
            events.accept(object("method", "disconnected"));
            throw new McpFailure("Codex 响应超时，请重新连接。");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new McpFailure("已中止 Codex 请求。");
        } catch (ExecutionException failure) {
            throw new McpFailure("Codex 连接已断开。");
        } finally {
            requests.remove(id);
        }
    }

    synchronized void write(JsonObject message) {
        if (closed || writer == null) throw new McpFailure("Codex 尚未连接。");
        try {
            writer.write(JSON.toJson(message));
            writer.newLine();
            writer.flush();
        } catch (IOException error) {
            throw new McpFailure("Codex 连接已断开。");
        }
    }

    @Override
    public void close() {
        closed = true;
        requests.values().forEach(f -> f.completeExceptionally(new EOFException()));
        var p = process;
        if (p != null && p.isAlive()) {
            Thread.ofVirtual().start(() -> {
                p.onExit().orTimeout(3, TimeUnit.SECONDS).exceptionally(e -> p.destroyForcibly());
                try { p.getOutputStream().close(); } catch (IOException ignored) { p.destroy(); }
            });
        }
    }
}
