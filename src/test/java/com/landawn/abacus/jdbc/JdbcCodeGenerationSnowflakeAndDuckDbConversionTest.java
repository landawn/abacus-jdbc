package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.SqlCommentStyle;
import com.landawn.abacus.query.SqlDialect;

/**
 * INSERT-to-UPDATE conversion for the Snowflake and DuckDB syntax that the generic SQL scanner does not know: Snowflake
 * {@code //} line comments and the brace-delimited struct, map and object literals of both databases.
 */
class JdbcCodeGenerationSnowflakeAndDuckDbConversionTest extends JdbcCodeGenerationUtilTestSupport {

    private static DataSource dataSourceReporting(final String productName) throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final Connection conn = Mockito.mock(Connection.class);
        final DatabaseMetaData metaData = Mockito.mock(DatabaseMetaData.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn(productName);
        when(metaData.getIdentifierQuoteString()).thenReturn(SqlIdentifierUtil.quoteString(SqlDialect.ProductInfo.of(productName, "1")));
        when(metaData.getDatabaseProductVersion()).thenReturn("1.0");
        return dataSource;
    }

    private static String convert(final String product, final String insert, final String where) throws SQLException {
        return JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSourceReporting(product), insert, where);
    }

    @Test
    void snowflakeSlashCommentAfterTheLastValueKeepsItsLineFeedBeforeTheWhereClause() throws SQLException {
        // The comment used to be read as ordinary tokens and its LF dropped: "b = 2 // note WHERE id = 1" updates every row.
        assertEquals("UPDATE records SET a = 1, b = 2 // note\n WHERE id = 1",
                convert("Snowflake", "INSERT INTO records(a, b) VALUES (1, 2 // note\n)", "id = 1"));
        assertEquals("UPDATE records SET a = 1, b = 2 // note\r\n WHERE id = 1",
                convert("Snowflake", "INSERT INTO records(a, b) VALUES (1, 2 // note\r\n)", "id = 1"));
    }

    @Test
    void snowflakeSlashCommentHidesListDelimiters() throws SQLException {
        assertEquals("UPDATE records SET a = 1 // note, (still) comment\n, b = 2 WHERE id = 1",
                convert("Snowflake", "INSERT INTO records(a, b) VALUES (1 // note, (still) comment\n, 2)", "id = 1"));
        // Column comments are removed before the names are validated.
        assertEquals("UPDATE records SET a = 1, b = 2", convert("Snowflake", "INSERT INTO records(a // first, ) column\n, b) VALUES (1, 2)", null));
    }

    @ParameterizedTest
    @ValueSource(strings = { "--", "//" })
    void snowflakeLineCommentsContinueThroughABareCarriageReturn(final String marker) throws SQLException {
        // Ending the comment at the CR would place the second assignment and the WHERE clause on the comment line
        // whenever Snowflake reads the comment up to the LF.
        assertEquals("UPDATE records SET a = 1 " + marker + " note\r ) ,\n, b = 2 WHERE id = 1",
                convert("Snowflake", "INSERT INTO records(a, b) VALUES (1 " + marker + " note\r ) ,\n, 2)", "id = 1"));
        // A comment that is never ended by an LF hides the closing parenthesis.
        assertThrows(IllegalArgumentException.class, () -> convert("Snowflake", "INSERT INTO records(a, b) VALUES (1, 2 " + marker + " note\r)", "id = 1"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "DuckDB", "PostgreSQL", "MySQL" })
    void doubleSlashRemainsAnOperatorOutsideH2AndSnowflake(final String product) throws SQLException {
        assertEquals("UPDATE records SET score = 10 // 2, id = 1 WHERE id = 1",
                convert(product, "INSERT INTO records(score, id) VALUES (10 // 2, 1)", "id = 1"));
    }

    @Test
    void slashCommentDetectionDependsOnTheDialect() {
        final String sql = "a // b, c\r d\n e";
        assertTrue(JdbcCodeGenerationUtil.startsSqlComment(sql, 2, SqlCommentStyle.SNOWFLAKE));
        assertTrue(JdbcCodeGenerationUtil.startsSqlComment(sql, 2, SqlCommentStyle.H2));
        assertFalse(JdbcCodeGenerationUtil.startsSqlComment(sql, 2, SqlCommentStyle.FLAT_BLOCKS));
        assertFalse(JdbcCodeGenerationUtil.startsSqlComment(sql, 2, SqlCommentStyle.NESTED_BLOCKS));
        assertFalse(JdbcCodeGenerationUtil.startsSqlComment("a / b", 2, SqlCommentStyle.SNOWFLAKE));
        assertFalse(JdbcCodeGenerationUtil.startsSqlComment("a /", 2, SqlCommentStyle.SNOWFLAKE));

        // Snowflake comments run to the LF, H2 comments stop at the CR.
        assertEquals(sql.indexOf('\n'), JdbcCodeGenerationUtil.skipSqlComment(sql, 2, SqlCommentStyle.SNOWFLAKE, -1));
        assertEquals(sql.indexOf('\r'), JdbcCodeGenerationUtil.skipSqlComment(sql, 2, SqlCommentStyle.H2, -1));
        assertEquals(2, JdbcCodeGenerationUtil.skipSqlComment(sql, 2, SqlCommentStyle.FLAT_BLOCKS, -1));
        assertEquals("a // b".length(), JdbcCodeGenerationUtil.skipSqlComment("a // b", 2, SqlCommentStyle.SNOWFLAKE, -1));
    }

    @ParameterizedTest
    @ValueSource(strings = { "DuckDB", "Snowflake" })
    void structAndObjectLiteralsAreSingleValues(final String product) throws SQLException {
        // The commas between the fields used to split the literal: "Column count (2) does not match value count (3)".
        for (final String literal : new String[] { "{'x': 1, 'y': 2}", "{'x': {'y': [1, 2], 'z': '}, ('}, 'w': (1)}", "{'a': '{', 'b': $$ }, $$}",
                "{'k': 1 /* }, */, 'm': 2}" }) {
            assertEquals("UPDATE records SET s = " + literal + ", b = 3 WHERE id = 1",
                    convert(product, "INSERT INTO records(s, b) VALUES (" + literal + ", 3)", "id = 1"), literal);
        }
    }

    @Test
    void duckDbMapLiteralsAreSingleValues() throws SQLException {
        assertEquals("UPDATE records SET m = MAP {'k1': 1, 'k2': 2}, b = 3",
                convert("DuckDB", "INSERT INTO records(m, b) VALUES (MAP {'k1': 1, 'k2': 2}, 3)", null));
    }

    @ParameterizedTest
    @ValueSource(strings = { "DuckDB", "Snowflake" })
    void bracesDoNotDisturbNamedParametersOrJdbcEscapes(final String product) throws SQLException {
        assertEquals("UPDATE records SET a = #{amount, jdbcType=BIGINT}, b = {fn CONCAT('x', 'y')}, c = {d '2024-01-02'}",
                convert(product, "INSERT INTO records(a, b, c) VALUES (#{amount, jdbcType=BIGINT}, {fn CONCAT('x', 'y')}, {d '2024-01-02'})", null));
        // A stray closing brace is ordinary text, as before.
        assertEquals("UPDATE records SET a = }, b = 2", convert(product, "INSERT INTO records(a, b) VALUES (}, 2)", null));
        // An unclosed brace keeps the list open.
        assertThrows(IllegalArgumentException.class, () -> convert(product, "INSERT INTO records(a, b) VALUES ({'x': 1, 2)", null));
    }

    @ParameterizedTest
    @ValueSource(strings = { "PostgreSQL", "H2", "MySQL" })
    void otherDatabasesStillSplitAtCommasInsideBraces(final String product) throws SQLException {
        // Braces are not literal delimiters there. The list keeps its previous reading.
        assertThrows(IllegalArgumentException.class, () -> convert(product, "INSERT INTO records(s, b) VALUES ({'x': 1, 'y': 2}, 3)", null));
        assertEquals("UPDATE records SET a = {fn CONCAT('x', 'y')}, b = 2",
                convert(product, "INSERT INTO records(a, b) VALUES ({fn CONCAT('x', 'y')}, 2)", null));
    }
}
