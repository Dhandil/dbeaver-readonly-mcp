package io.github.dhandil.dbeaver.mcp;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.Select;

final class ReadOnlySql {
    private static final int MAX_SQL_LENGTH = 16_000;
    private static final Pattern TOKEN = Pattern.compile(
        "[ \\t\\r\\n]+|--|/\\*|\\*/|'(?:''|[^'\\p{Cntrl}])*'|\"(?:\"\"|[^\"\\p{Cntrl}])+\""
            + "|[\\p{L}_][\\p{L}\\p{N}_$]*|[0-9]+|<=|>=|<>|!=|\\|\\||[.,()*+/%=<>-]"
    );

    private static final Set<String> FORBIDDEN = Set.of(
        "ALTER", "ANALYZE", "BEGIN", "CALL", "COMMIT", "COPY", "CREATE", "CURRVAL",
        "DECLARE", "DELETE", "DROP", "EXEC", "EXECUTE", "FOR", "FUNCTION", "GRANT",
        "INSERT", "INTO", "LOCK", "MERGE", "NEXTVAL", "PROCEDURE", "REVOKE",
        "ROLLBACK", "SET", "TRUNCATE", "UPDATE", "VACUUM"
    );

    private static final Set<String> UNACCEPTED_TOKENS = Set.of("--", "/*", "*/", "\"NEXTVAL\"", "\"CURRVAL\"");

    private static final Set<String> GROUPING = Set.of(
        "AND", "ANY", "AS", "BY", "ELSE", "EXISTS", "FROM", "HAVING", "IN", "JOIN",
        "NOT", "ON", "OR", "OVER", "SELECT", "SOME", "THEN", "UNION", "WHEN", "WHERE"
    );

    private static final Set<String> FUNCTIONS = Set.of(
        "ABS", "AVG", "CAST", "CEIL", "COALESCE", "COUNT", "DENSE_RANK", "EXTRACT",
        "FLOOR", "LAG", "LEAD", "LENGTH", "LOWER", "LTRIM", "MAX", "MIN", "NULLIF",
        "NVL", "RANK", "ROUND", "ROW_NUMBER", "RTRIM", "SUBSTR", "SUBSTRING", "SUM",
        "TO_CHAR", "TO_DATE", "TRIM", "UPPER", "VARCHAR", "VARCHAR2", "CHAR",
        "DECIMAL", "NUMBER", "NUMERIC"
    );

    static String validate(String input) {
        if (input.length() > MAX_SQL_LENGTH) {
            throw new McpFailure("SQL 最长 16000 个字符。");
        }
        String sql = input.strip();
        if (sql.endsWith(";")) {
            sql = sql.substring(0, sql.length() - 1).stripTrailing();
        }
        if (sql.isEmpty() || sql.indexOf('\\') >= 0) {
            throw rejected();
        }

        var matcher = TOKEN.matcher(sql);
        String previous = "";
        String beforePrevious = "";
        int position = 0;
        int depth = 0;
        while (position < sql.length()) {
            matcher.region(position, sql.length());
            if (!matcher.lookingAt()) {
                throw rejected();
            }
            String token = matcher.group().toUpperCase(Locale.ROOT);
            position = matcher.end();
            if (token.isBlank()) {
                continue;
            }
            if (FORBIDDEN.contains(token) || UNACCEPTED_TOKENS.contains(token)) {
                throw rejected();
            }
            if ("(".equals(token)) {
                if (++depth > 30) {
                    throw rejected();
                }
                validateParenthesis(previous, beforePrevious);
            } else if (")".equals(token) && --depth < 0) {
                throw rejected();
            }
            beforePrevious = previous;
            previous = token;
        }

        if (depth != 0) {
            throw rejected();
        }
        try {
            if (!(CCJSqlParserUtil.parse(sql, parser -> parser.withTimeOut(1500)) instanceof Select)) {
                throw rejected();
            }
        } catch (JSQLParserException error) {
            throw rejected();
        }
        return sql;
    }

    private static void validateParenthesis(String previous, String beforePrevious) {
        if (previous.isEmpty()) {
            return;
        }
        int first = previous.codePointAt(0);
        if (first == '"' || Character.isLetter(first) || first == '_') {
            if (".".equals(beforePrevious) || !(GROUPING.contains(previous) || FUNCTIONS.contains(previous))) {
                throw rejected();
            }
        }
    }

    private static IllegalArgumentException rejected() {
        return new McpFailure(
            "仅支持单条 SELECT 或 WITH…SELECT、常用内置函数和普通连接查询。请去掉注释、锁定子句、自定义函数或其他不支持的语法。"
        );
    }
}

