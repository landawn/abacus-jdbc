package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.SqlDialect.ProductInfo;

/**
 * Comments between the column list, {@code VALUES} and the value list, and after the value list, carry no SQL and must not
 * make {@link JdbcCodeGenerationUtil#convertInsertSqlToUpdateSql(Connection, String, String)} reject a valid statement.
 */
class JdbcCodeGenerationInsertConversionCommentTest extends TestBase {

    private static Connection connectionReporting(final String productName) throws SQLException {
        final Connection conn = Mockito.mock(Connection.class);
        final DatabaseMetaData metaData = Mockito.mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn(productName);
        when(metaData.getIdentifierQuoteString()).thenReturn(SqlIdentifierUtil.quoteString(ProductInfo.of(productName, "1")));
        when(metaData.getDatabaseProductVersion()).thenReturn("1.0");
        return conn;
    }

    private static String convert(final String product, final String insertSql, final String where) throws SQLException {
        return JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connectionReporting(product), insertSql, where);
    }

    @Test
    void commentsBetweenColumnListValuesKeywordAndValueListAreSkipped() throws SQLException {
        assertEquals("UPDATE t SET a = 1, b = 2 WHERE id = 3", convert("PostgreSQL", "INSERT INTO t(a, b) /* note */ VALUES /* tuple */ (1, 2)", "id = 3"));
        assertEquals("UPDATE t SET a = 1, b = 2 WHERE id = 3", convert("PostgreSQL", "INSERT INTO t(a, b) -- note\nVALUES -- tuple\n(1, 2)", "id = 3"));
        assertEquals("UPDATE t SET a = 1 WHERE id = 3", convert("MySQL", "INSERT INTO t(a)\n# note\nVALUES(1)", "id = 3"));
        assertEquals("UPDATE t SET a = 1 WHERE id = 3", convert("H2", "INSERT INTO t(a) // note\nVALUES/**/(1)", "id = 3"));
    }

    @Test
    void trailingCommentsAreDroppedSoTheWhereClauseStaysOutsideThem() throws SQLException {
        assertEquals("UPDATE t SET a = 1, b = 2 WHERE id = 3", convert("PostgreSQL", "INSERT INTO t(a, b) VALUES (1, 2) -- seed row", "id = 3"));
        assertEquals("UPDATE t SET a = 1, b = 2 WHERE id = 3", convert("PostgreSQL", "INSERT INTO t(a, b) VALUES (1, 2); -- seed row\n", "id = 3"));
        assertEquals("UPDATE t SET a = 1 WHERE id = 3", convert("Oracle", "INSERT INTO t(a) VALUES (1) /* x */ ; /* y */", "id = 3"));
        assertEquals("UPDATE t SET a = 1 WHERE id = 3", convert("MySQL", "INSERT INTO t(a) VALUES (1); # seed row", "id = 3"));
    }

    @Test
    void sqlAfterTheTupleIsStillRejected() {
        assertThrows(IllegalArgumentException.class, () -> convert("PostgreSQL", "INSERT INTO t(a) VALUES (1) /* x */ RETURNING a", null));
        assertThrows(IllegalArgumentException.class, () -> convert("PostgreSQL", "INSERT INTO t(a) VALUES (1); -- x\nDELETE FROM t", null));
        assertThrows(IllegalArgumentException.class, () -> convert("PostgreSQL", "INSERT INTO t(a) VALUES (1);;", null));
        // MySQL executes version comments, so one after the tuple is a clause, not a comment.
        assertThrows(IllegalArgumentException.class, () -> convert("MySQL", "INSERT INTO t(a) VALUES (1) /*!50000 ON DUPLICATE KEY UPDATE a = 2 */", null));
        assertThrows(IllegalArgumentException.class, () -> convert("MariaDB", "INSERT INTO t(a) /*M!100000 */ VALUES (1)", null));
        // MySQL needs whitespace after "--": "--x" is not a comment.
        assertThrows(IllegalArgumentException.class, () -> convert("MySQL", "INSERT INTO t(a) VALUES (1) --x", null));

        final IllegalArgumentException unclosed = assertThrows(IllegalArgumentException.class,
                () -> convert("PostgreSQL", "INSERT INTO t(a) VALUES (1) /* x", null));
        assertTrue(unclosed.getMessage().contains("unclosed block comment"), unclosed.getMessage());
    }
}
