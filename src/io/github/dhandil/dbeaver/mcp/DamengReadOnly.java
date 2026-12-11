package io.github.dhandil.dbeaver.mcp;

import java.sql.Connection;
import java.sql.SQLException;

final class DamengReadOnly {
    static final int TIMEOUT_SECONDS = 15;

    interface Operation<T> {
        T read(Connection connection) throws SQLException;
    }

    static <T> T run(Connection connection, Operation<T> operation) throws SQLException {
        connection.setAutoCommit(false);
        if (connection.getAutoCommit()) {
            throw new SQLException("达梦驱动没有关闭自动提交。");
        }
        T result;
        try {
            try (var statement = connection.createStatement()) {
                statement.setQueryTimeout(TIMEOUT_SECONDS);
                statement.execute("SET TRANSACTION READ ONLY");
            } catch (SQLException error) {
                throw new SQLException("无法开启达梦只读事务，查询已取消。", error.getSQLState(), error);
            }
            result = operation.read(connection);
        } catch (SQLException | RuntimeException | Error primary) {
            rollback(connection, primary);
            throw primary;
        }
        connection.rollback();
        return result;
    }

    /** A failed rollback must not replace the exception that explains why the query stopped. */
    private static void rollback(Connection connection, Throwable primary) {
        try {
            connection.rollback();
        } catch (SQLException failure) {
            primary.addSuppressed(failure);
        }
    }
}

