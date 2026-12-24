package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.ParsedSql;

/** SQLite accepts a single-quoted alias after any selected expression, including every bind parameter syntax. */
class DaoSqlLiteralsSqliteParameterAliasTest extends TestBase {

    private static String rewriteLastString(final String sql, final int previousStart, final int previousEnd) {
        final int start = sql.indexOf('\'');
        final int closing = sql.lastIndexOf('\'');
        final StringBuilder result = new StringBuilder(sql.substring(0, start));
        new DaoSqlLiterals.Sqlite(false).appendTo(result, sql, start, closing, previousStart, previousEnd);
        return result.append(sql, closing + 1, sql.length()).toString();
    }

    @ParameterizedTest
    @ValueSource(strings = { "?", "?1", ":p", "@p", "$p", "#p", "#{p}" })
    void quotedStringAfterABindParameterIsAnAlias(final String parameter) {
        assertEquals("SELECT " + parameter + " [al\\], x", rewriteLastString("SELECT " + parameter + " 'al\\', x", 7, 7 + parameter.length()));
    }

    @Test
    void aliasLeavesTheSurroundingNamedParametersVisible() {
        final String sql = rewriteLastString("SELECT :p 'al\\' FROM t WHERE b = :b", 7, 9);
        assertEquals("SELECT :p [al\\] FROM t WHERE b = :b", sql);
        assertEquals(2, ParsedSql.parse(sql).parameterCount());
    }

    @Test
    void quotedStringAfterAnOperatorIsStillAValue() {
        assertEquals("a = REPLACE('v\\\\', '\\\\', CHAR(92))", rewriteLastString("a = 'v\\'", 2, 3));
    }
}
