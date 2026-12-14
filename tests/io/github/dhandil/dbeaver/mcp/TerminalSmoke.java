package io.github.dhandil.dbeaver.mcp;

import java.nio.file.Path;

public final class TerminalSmoke {
    public static void main(String[] args) {
        try {
            TerminalBridge.checkService();
            throw new AssertionError("服务未启动时应提示用户");
        } catch (McpFailure expected) {
            // Isolated test directory intentionally has no service.
        }
        try (var bridge = new TerminalBridge()) {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    System.in.read();
                } catch (java.io.IOException ignored) {
                    // Treat a closed test pipe like a disposed view.
                }
                bridge.close();
            });
            bridge.run(Path.of(args[0]), System.out::println);
        }
    }
}
