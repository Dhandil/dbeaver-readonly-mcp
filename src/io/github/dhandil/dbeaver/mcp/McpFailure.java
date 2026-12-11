package io.github.dhandil.dbeaver.mcp;

/** An error message deliberately written for the MCP caller. */
final class McpFailure extends IllegalArgumentException {
    McpFailure(String message) {
        super(message);
    }
}
