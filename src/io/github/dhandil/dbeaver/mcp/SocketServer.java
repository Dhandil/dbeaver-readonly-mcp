package io.github.dhandil.dbeaver.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import org.jkiss.dbeaver.DBException;

final class SocketServer implements AutoCloseable {
    interface Tools {
        Object call(String tool, JsonObject arguments) throws DBException, SQLException;
    }

    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT)
        .disableHtmlEscaping().serializeNulls().create();
    private static final int MAX_REQUEST_BYTES = 80_000;
    private static final int READ_TIMEOUT_MILLIS = 5_000;
    private static final int READ_POLL_MILLIS = 10;
    private static final int SOCKET_TYPE = 0140000;
    private static final int FILE_TYPE_MASK = 0170000;

    private final Path path;
    private final ServerSocketChannel server;
    private final FileChannel lockFile;
    private final FileLock lock;
    private final Tools tools;
    private final AuditLog audit;
    private final Thread worker;
    private static final int MAX_CLIENTS = 32;
    private final java.util.Set<SocketChannel> clients = new java.util.HashSet<>();
    private final java.util.concurrent.Semaphore ordinaryRequests = new java.util.concurrent.Semaphore(8);
    private boolean closed;

    static SocketServer start(Path directory, Tools tools) throws IOException {
        return start(directory, tools, new AuditLog());
    }

    static SocketServer start(Path directory, Tools tools, AuditLog audit) throws IOException {
        var ownerOnly = PosixFilePermissions.fromString("rwx------");
        try {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(ownerOnly));
        } catch (FileAlreadyExistsException ignored) {
            // Verify the existing directory before using it.
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
            || !Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS).equals(ownerOnly)
            || !Files.getOwner(directory).equals(Files.getOwner(Path.of(System.getProperty("user.home"))))) {
            throw new IOException("MCP 目录必须由当前用户所有，且权限为 700。");
        }
        Path path = directory.resolve("mcp.sock");
        FileChannel lockFile = FileChannel.open(directory.resolve("server.lock"),
            Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            FileLock lock = lockFile.tryLock();
            if (lock == null) {
                throw new IOException("另一个 DBeaver 实例已经启动只读 MCP。");
            }
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                int mode = (int) Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS);
                if ((mode & FILE_TYPE_MASK) != SOCKET_TYPE) {
                    throw new IOException("MCP 套接字路径有同名文件。");
                }
                Files.delete(path);
            }

            ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            try {
                server.bind(UnixDomainSocketAddress.of(path));
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
                return new SocketServer(path, server, lockFile, lock, tools, audit);
            } catch (IOException | RuntimeException failure) {
                if (server.getLocalAddress() != null) {
                    Files.deleteIfExists(path);
                }
                server.close();
                throw failure;
            }
        } catch (OverlappingFileLockException failure) {
            lockFile.close();
            throw new IOException("只读 MCP 已经启动。", failure);
        } catch (IOException | RuntimeException failure) {
            lockFile.close();
            throw failure;
        }
    }

    private SocketServer(Path path, ServerSocketChannel server, FileChannel lockFile, FileLock lock, Tools tools, AuditLog audit) {
        this.path = path;
        this.server = server;
        this.lockFile = lockFile;
        this.lock = lock;
        this.tools = tools;
        this.audit = audit;
        this.worker = Thread.ofPlatform().daemon().name("DBeaver Read-Only MCP").unstarted(this::serve);
        worker.start();
    }

    private void serve() {
        while (server.isOpen() && !Thread.currentThread().isInterrupted()) {
            try {
                SocketChannel client = server.accept();
                synchronized (clients) {
                    if (closed || clients.size() >= MAX_CLIENTS) {
                        client.close();
                        continue;
                    }
                    clients.add(client);
                }
                try {
                    Thread.ofVirtual().name("DBeaver Read-Only MCP request").start(() -> handle(client));
                } catch (RuntimeException | Error failure) {
                    synchronized (clients) { clients.remove(client); }
                    try { client.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
                    throw failure;
                }
            } catch (IOException ignored) {
                // A disconnected client only interrupts its own request.
            } catch (VirtualMachineError error) {
                throw error;
            } catch (Error ignored) {
                // A failed accept must not end the service.
            }
        }
    }

    private void handle(SocketChannel client) {
        try (client) {
            String request = readLine(client);
            var reply = new java.util.HashMap<>(dispatch(request));
            reply.put("protocol", 5);
            byte[] response = (JSON.toJson(reply) + "\n").getBytes(StandardCharsets.UTF_8);
            ByteBuffer bytes = ByteBuffer.wrap(response);
            while (bytes.hasRemaining()) {
                client.write(bytes);
            }
        } catch (IOException ignored) {
            // A disconnected client only interrupts its own request.
        } catch (VirtualMachineError error) {
            throw error;
        } catch (Error ignored) {
            // A failed request must not end the service; the next one starts clean.
        } finally {
            synchronized (clients) { clients.remove(client); }
        }
    }

    /**
     * A local client that connects and then stays silent would otherwise hold the request slot forever,
     * so the read polls with a deadline instead of blocking indefinitely.
     */
    private static String readLine(SocketChannel client) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(4096);
        var request = new ByteArrayOutputStream();
        long deadline = System.nanoTime() + READ_TIMEOUT_MILLIS * 1_000_000L;
        client.configureBlocking(false);
        try {
            while (true) {
                int read = client.read(buffer);
                if (read < 0) {
                    throw new IOException("MCP 客户端没有发送完整请求。");
                }
                if (read == 0) {
                    if (System.nanoTime() - deadline >= 0) {
                        throw new IOException("MCP 客户端没有及时发送请求。");
                    }
                    Thread.sleep(READ_POLL_MILLIS);
                    continue;
                }
                buffer.flip();
                while (buffer.hasRemaining()) {
                    byte value = buffer.get();
                    if (value == '\n') {
                        return request.toString(StandardCharsets.UTF_8);
                    }
                    if (request.size() == MAX_REQUEST_BYTES) {
                        throw new IOException("MCP 请求超过大小限制。");
                    }
                    request.write(value);
                }
                buffer.clear();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("MCP 读取被中断。", interrupted);
        } finally {
            client.configureBlocking(true);
        }
    }

    private static Map<String,Object> measured(Map<String,Object> response) {
        AuditLog.current.get().output = JSON.toJson(response).getBytes(StandardCharsets.UTF_8).length;
        return response;
    }

    private Map<String, Object> dispatch(String request) {
        long started = System.nanoTime();
        AuditLog.begin(request);
        String name = null;
        boolean success = false;
        boolean admitted = false;
        try {
            JsonObject call = JSON.fromJson(request, JsonObject.class);
            if (call == null || !call.has("arguments") || !call.get("arguments").isJsonObject()) {
                throw new McpFailure("MCP 请求参数无效。");
            }
            name = DatabaseTools.requiredText(call, "name", 40);
            if (!java.util.Set.of("get_database_context", "get_query_status", "cancel_query").contains(name)) {
                admitted = ordinaryRequests.tryAcquire();
                if (!admitted) throw new McpFailure("MCP 在途请求已达上限，请稍后重试。");
            }
            var response = Map.of("data", tools.call(name, call.getAsJsonObject("arguments")));
            var measuredResponse = measured(response);
            success = true;
            return measuredResponse;
        } catch (McpFailure error) {
            return measured(Map.of("error", error.getMessage()));
        } catch (SQLException error) {
            return measured(Map.of("error", "达梦查询未完成（数据库错误码 " + error.getErrorCode()
                + "）。" + (error.getCause() instanceof SQLException && error.getErrorCode() == 0
                    ? "请检查只读事务是否可用。" : "请在 DBeaver 核对 SQL 和权限。")));
        } catch (DBException error) {
            return measured(Map.of("error", "达梦连接或查询未完成。请在 DBeaver 检查连接与认证状态。"));
        } catch (RuntimeException error) {
            return measured(Map.of("error", "MCP 请求格式无效，或者插件无法处理这次调用。"));
        } catch (VirtualMachineError error) {
            throw error;
        } catch (Error error) {
            return measured(Map.of("error", "插件无法处理这次调用，请确认 DBeaver 版本与插件匹配。"));
        } finally {
            if (admitted) ordinaryRequests.release();
            audit.add(name, success, started);
        }
    }

    boolean alive() {
        return worker.isAlive();
    }

    @Override
    public void close() throws IOException {
        synchronized (clients) {
            closed = true;
            for (SocketChannel client : clients) {
                try { client.close(); } catch (IOException ignored) { }
            }
        }
        try {
            server.close();
            worker.interrupt();
            Files.deleteIfExists(path);
        } finally {
            try {
                lock.release();
            } finally {
                lockFile.close();
            }
        }
    }
}

