package io.github.dhandil.dbeaver.mcp;

import com.google.gson.JsonObject;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class Smoke {
    public static void main(String[] args) throws Exception {
        validateQueries();
        verifyTransaction();
        verifyPrivacy();
        verifyQueryJob();
        verifySocket();
    }

    private static void validateQueries() {
        for (String sql : List.of(
            "SELECT 1 FROM DUAL",
            "SELECT ';--不是注释' AS \"说明\" FROM DUAL;",
            """
            WITH cg AS (
                SELECT DISTINCT c.CTRCT_NUM, c.OPERATOR_NM, r.GNT_NUM
                FROM COP_OPR.COP_CTRCT_INFO c
                JOIN COP_OPR.COP_CTRCT_GNTR_INFO r ON r.CTRCT_NUM = c.CTRCT_NUM
                WHERE c.DEL_FLG = '0' AND c.flow_aprvl_ste_code <> '060'
            )
            SELECT cg.OPERATOR_NM AS "运营商",
                   CASE COALESCE(n.GNT_WAY_CODE, '1')
                       WHEN '0' THEN '担保函'
                       WHEN '1' THEN '担保合同'
                   END AS "担保类型"
            FROM cg
            LEFT JOIN COP_OPR.COP_NATURAL_GNTR_INFO n
                ON n.GNT_NUM = cg.GNT_NUM
                AND (n.GNT_WAY_CODE = '1' OR (n.GNT_WAY_CODE = '0' AND n.CTRCT_NUM = cg.CTRCT_NUM))
            WHERE COALESCE(n.GNT_NUM, '0') <> '0';
            """,
            "SELECT COUNT(*) FROM COP_OPR.COP_CTRCT_INFO"
        )) {
            ReadOnlySql.validate(sql);
        }
        for (String sql : List.of(
            "DELETE FROM test", "UPDATE test SET id = 1", "INSERT INTO test VALUES (1)",
            "CREATE TABLE t (id INT)", "DROP TABLE t", "COMMIT", "CALL do_work()",
            "SELECT 1 FROM DUAL; DELETE FROM test",
            "WITH c AS (DELETE FROM t RETURNING id) SELECT * FROM c",
            "SELECT * FROM test FOR UPDATE", "SELECT ID INTO backup FROM test",
            "SELECT seq.NEXTVAL FROM DUAL", "SELECT seq.\"NEXTVAL\" FROM DUAL",
            "SELECT schema.ABS(1) FROM DUAL", "SELECT hidden_fn() FROM DUAL",
            "SELECT f() FROM test", "SELECT * FROM test@remote",
            "SELECT 1 FROM DUAL /* 检查 */", "SELECT 1 SELECT 2"
        )) {
            try {
                ReadOnlySql.validate(sql);
                throw new AssertionError("意外允许的 SQL " + sql);
            } catch (IllegalArgumentException expected) {
                // Expected denial before connecting.
            }
        }
    }

    private static void verifyTransaction() throws Exception {
        List<String> events = new ArrayList<>();
        Connection connection = fakeConnection(events, false);
        DamengReadOnly.run(connection, db -> {
            try (var query = db.prepareStatement("SELECT 1 FROM DUAL")) {
                query.executeQuery();
            }
            return null;
        });
        require(events.equals(List.of(
            "autoCommit=false", "SET TRANSACTION READ ONLY", "SELECT 1 FROM DUAL", "rollback"
        )), events.toString());

        events.clear();
        try {
            DamengReadOnly.run(fakeConnection(events, true), db -> {
                throw new AssertionError("只读事务失败时仍进入查询。");
            });
            throw new AssertionError("失败的只读事务未报告。");
        } catch (SQLException expected) {
            require(events.equals(List.of("autoCommit=false", "SET TRANSACTION READ ONLY", "rollback")),
                events.toString());
        }

        events.clear();
        try {
            DamengReadOnly.run(connection, ignored -> {
                throw new SQLException("查询失败");
            });
            throw new AssertionError("查询失败未报告。");
        } catch (SQLException expected) {
            require(events.getLast().equals("rollback"), "查询失败时没有回滚");
        }
    }

    private static Connection fakeConnection(List<String> events, boolean failSetup) {
        return proxy(Connection.class, (object, method, args) -> switch (method.getName()) {
            case "setAutoCommit" -> { events.add("autoCommit=" + args[0]); yield null; }
            case "getAutoCommit" -> false;
            case "rollback" -> { events.add("rollback"); yield null; }
            case "createStatement" -> proxy(Statement.class, (statement, action, parameters) -> {
                switch (action.getName()) {
                    case "setQueryTimeout", "close":
                        return null;
                    case "execute":
                        events.add((String) parameters[0]);
                        if (failSetup) {
                            throw new SQLException("模拟达梦拒绝只读事务");
                        }
                        return false;
                    default:
                        throw new AssertionError(action);
                }
            });
            case "prepareStatement" -> {
                String sql = (String) args[0];
                yield proxy(PreparedStatement.class, (statement, action, parameters) -> {
                    switch (action.getName()) {
                        case "executeQuery":
                            events.add(sql);
                            return null;
                        case "close":
                            return null;
                        default:
                            throw new AssertionError(action);
                    }
                });
            }
            default -> throw new AssertionError(method);
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static void verifyPrivacy() {
        require(WorkbenchTools.validCsvName("测试导出.csv"), "ordinary CSV name was rejected");
        require(!WorkbenchTools.validCsvName("../outside.csv"), "CSV name escaped Downloads");
        require(!WorkbenchTools.validCsvName("/tmp/outside.csv"), "absolute path escaped Downloads");
        require(!WorkbenchTools.validCsvName("outside.txt"), "non-CSV extension accepted");

        require(WorkbenchTools.allowedScalar("jdbc:dm://1.2.3.4:5236") == null, "JDBC URL crossed the boundary");
        require(WorkbenchTools.allowedScalar("password = hidden") == null, "Password crossed the boundary");
        require(WorkbenchTools.allowedScalar("alice@example.com") == null, "Email crossed the boundary");
        require(WorkbenchTools.allowedScalar("普通结果").equals("普通结果"), "Explicitly shared ordinary value rejected");
        require(WorkbenchTools.errorCategory("Syntax error: password = hidden").equals("SQL 语法错误"),
            "Unstructured error was exposed");
        AuditLog log = new AuditLog();
        for (int i = 0; i < 110; i++) {
            log.add("run_query", true, System.nanoTime());
        }
        log.add("password = hidden", false, System.nanoTime());
        require(log.snapshot().size() == 100 && log.snapshot().getFirst().tool().equals("unknown"),
            "Audit log is unbounded or recorded arbitrary content");
    }

    private static void verifyQueryJob() throws Exception {
        var finished = new DatabaseTools.QueryJob();
        finished.finish(Map.of("rows_loaded", 7));
        require(!finished.requestCancel(), "A finished query accepted a cancel request.");
        require("completed".equals(finished.describe().get("state")), "A late cancel rewrote a finished query.");
        require(((Map<?, ?>) finished.describe().get("summary")).containsKey("rows_loaded"),
            "A late cancel hid the rows of a finished query.");

        var running = new DatabaseTools.QueryJob();
        require(running.requestCancel(), "A running query refused a cancel request.");
        require(!running.requestCancel(), "Repeated cancellation was accepted.");
        require(running.running(), "A cancel request ended the query before the driver confirmed it.");
        require(Boolean.TRUE.equals(running.describe().get("cancel_requested")), "The cancel request was not reported.");
        running.cancel();
        require("canceled".equals(running.describe().get("state")), "An explicit cancel never reached canceled.");
        require(((Map<?, ?>) running.describe().get("summary")).isEmpty(), "A canceled query still reported a summary.");

        var failed = new DatabaseTools.QueryJob();
        failed.fail(false, new SQLException("boom", "state", 42));
        require("failed".equals(failed.describe().get("state")), "A failure never reached failed.");
        require(Integer.valueOf(42).equals(((Map<?, ?>) failed.describe().get("summary")).get("error_code")),
            "A failure lost its database error code.");

        var canceled = new DatabaseTools.QueryJob();
        canceled.requestCancel();
        canceled.fail(true, new SQLException("boom", "state", 42));
        require("canceled".equals(canceled.describe().get("state")), "A canceled failure was reported as failed.");

        // Whichever side wins, rows that already arrived must stay completed.
        for (int round = 0; round < 500; round++) {
            var racing = new DatabaseTools.QueryJob();
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            var workers = List.of(
                Thread.ofVirtual().start(() -> {
                    try { barrier.await(); } catch (Exception ignored) { }
                    racing.requestCancel();
                }),
                Thread.ofVirtual().start(() -> {
                    try { barrier.await(); } catch (Exception ignored) { }
                    racing.finish(Map.of("rows_loaded", 1));
                }));
            for (var worker : workers) {
                worker.join();
            }
            require("completed".equals(racing.describe().get("state")),
                "A late cancel rewrote the terminal state in round " + round);
        }
    }

    private static void verifySocket() throws Exception {
        Path path = Path.of(System.getenv("DBEAVER_READONLY_MCP_DIR"));
        try (var server = SocketServer.start(path, Smoke::fakeTool)) {
            try {
                SocketServer.start(path, Smoke::fakeTool).close();
                throw new AssertionError("重复启动未拒绝。");
            } catch (java.io.IOException expected) {
                // The active server retains the socket.
            }
            System.out.println("READY");
            System.in.read();
        }
        require(!java.nio.file.Files.exists(path.resolve("mcp.sock")), "停止后套接字仍在。");
    }

    private static Object fakeTool(String name, JsonObject arguments) {
        return switch (name) {
            case "get_service_status" -> Map.of("running", true);
            case "list_connections" -> List.of(Map.of("name", "隔离测试", "database", "DM8"));
            case "run_query" -> {
                String sql = ReadOnlySql.validate(DatabaseTools.requiredText(arguments, "sql", 16_000));
                if (sql.contains("SLOW")) {
                    // Long enough for the bridge to read its cancel notification before this returns.
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                yield Map.of("columns", List.of("查询"), "rows", List.of(List.of(sql)), "truncated", false);
            }
            default -> throw new IllegalArgumentException("未知工具");
        };
    }

    private static void require(boolean success, String description) {
        if (!success) {
            throw new AssertionError(description);
        }
    }
}

