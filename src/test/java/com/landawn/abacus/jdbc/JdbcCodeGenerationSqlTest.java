package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.query.SqlDialect.ProductInfo;

class JdbcCodeGenerationSqlTest extends JdbcCodeGenerationUtilTestSupport {

    @Test
    void nullExclusionsDoNotMaskValidColumnNames() {
        assertEquals("INSERT INTO order_history(id, status) VALUES (?, ?)",
                JdbcCodeGenerationUtil.generateInsertSql(connection, "order_history", Arrays.asList(null, "createdAt", null)));
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 2 })
    void rejectsChangingSelectionsBeforeTheyCanDropPredicatesOrExclusions(final int initialSize) {
        // Model a live view that changes between reading its size and obtaining its iterator.
        final Collection<String> columns = new AbstractCollection<>() {
            @Override
            public int size() {
                return initialSize;
            }

            @Override
            public Iterator<String> iterator() {
                return List.of("id").iterator();
            }
        };
        final DataSource source = Mockito.mock(DataSource.class);
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, columns, null));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(source, "order_history", null, columns, null));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history", columns, null));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(source, "order_history", columns));
        Mockito.verifyNoInteractions(connection, source);
    }

    @ParameterizedTest
    @CsvSource({ "sql,false", "sql,true", "entity,false", "entity,true" })
    void successfulPostgresTableProbesReleaseOnlyTransactionalSavepoints(final String generator, final boolean autoCommit) throws SQLException {
        when(databaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(connection.getAutoCommit()).thenReturn(autoCommit);
        final Savepoint savepoint = Mockito.mock(Savepoint.class);
        when(connection.setSavepoint()).thenReturn(savepoint);

        if ("entity".equals(generator)) {
            setupFullGenerateEntityClassMock();
            assertTrue(JdbcCodeGenerationUtil.generateEntityClass(connection, "order_history").contains("class OrderHistory"));
        } else {
            assertEquals("INSERT INTO order_history(id, status) VALUES (?, ?)",
                    JdbcCodeGenerationUtil.generateInsertSql(connection, "order_history", List.of("createdAt")));
        }

        if (autoCommit) {
            Mockito.verify(connection, Mockito.never()).setSavepoint();
            Mockito.verify(connection, Mockito.never()).releaseSavepoint(ArgumentMatchers.any());
        } else {
            final var order = Mockito.inOrder(connection, preparedStatement);
            order.verify(connection).setSavepoint();
            order.verify(preparedStatement).close();
            order.verify(connection).releaseSavepoint(savepoint);
        }
        Mockito.verify(connection, Mockito.never()).rollback(ArgumentMatchers.any());
        Mockito.verify(connection, Mockito.never()).rollback();
        Mockito.verify(connection, Mockito.never()).commit();
        Mockito.verify(connection, Mockito.never()).close();
    }

    @Test
    void failedPostgresColumnProbeRollsBackOnlyToItsSavepoint() throws SQLException {
        when(databaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(connection.getAutoCommit()).thenReturn(false);
        final Savepoint savepoint = Mockito.mock(Savepoint.class);
        when(connection.setSavepoint()).thenReturn(savepoint);
        final SQLException missingTable = new SQLException("missing table", "42P01");
        when(preparedStatement.executeQuery()).thenThrow(missingTable);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "id"));

        assertSame(missingTable, thrown.getCause());
        final var order = Mockito.inOrder(connection, preparedStatement);
        order.verify(connection).setSavepoint();
        order.verify(preparedStatement).executeQuery();
        order.verify(preparedStatement).close();
        order.verify(connection).rollback(savepoint);
        order.verify(connection).releaseSavepoint(savepoint);
        Mockito.verify(connection, Mockito.never()).rollback();
        Mockito.verify(connection, Mockito.never()).close();
    }

    // Entity generation from a table name runs the same probe as the SQL generators.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedPostgresEntityProbeRollsBackOnlyToItsSavepoint(final boolean fromDataSource) throws SQLException {
        when(databaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(connection.getAutoCommit()).thenReturn(false);
        final Savepoint savepoint = Mockito.mock(Savepoint.class);
        when(connection.setSavepoint()).thenReturn(savepoint);
        final SQLException missingTable = new SQLException("missing table", "42P01");
        when(preparedStatement.getMetaData()).thenThrow(missingTable);
        when(preparedStatement.executeQuery()).thenThrow(missingTable);
        final DataSource source = Mockito.mock(DataSource.class);
        when(source.getConnection()).thenReturn(connection);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> {
            if (fromDataSource) {
                JdbcCodeGenerationUtil.generateEntityClass(source, "order_history");
            } else {
                JdbcCodeGenerationUtil.generateEntityClass(connection, "order_history");
            }
        });

        assertSame(missingTable, thrown.getCause());
        final var order = Mockito.inOrder(connection, preparedStatement);
        order.verify(connection).setSavepoint();
        order.verify(preparedStatement).close();
        order.verify(connection).rollback(savepoint);
        order.verify(connection).releaseSavepoint(savepoint);
        Mockito.verify(connection, Mockito.never()).rollback();
        Mockito.verify(connection, Mockito.times(fromDataSource ? 1 : 0)).close();
    }

    @Test
    void entityGenerationFromAQueryDoesNotSetASavepoint() throws SQLException {
        when(databaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(connection.getAutoCommit()).thenReturn(false);
        final SQLException missingTable = new SQLException("missing table", "42P01");
        when(preparedStatement.getMetaData()).thenThrow(missingTable);
        when(preparedStatement.executeQuery()).thenThrow(missingTable);

        assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "OrderHistory", "SELECT * FROM order_history WHERE 1 > 2"));
        Mockito.verify(connection, Mockito.never()).setSavepoint();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void updateCapturesKeysAndExclusionsBeforeAcquiringConnection(final boolean named) throws SQLException {
        final List<String> keys = new ArrayList<>(List.of("id"));
        final List<String> excluded = new ArrayList<>(List.of("createdAt"));
        final DataSource source = Mockito.mock(DataSource.class);
        when(source.getConnection()).thenAnswer(invocation -> {
            keys.clear();
            excluded.clear();
            return connection;
        });

        final String sql = named ? JdbcCodeGenerationUtil.generateNamedUpdateSql(source, "order_history", excluded, keys, null)
                : JdbcCodeGenerationUtil.generateUpdateSql(source, "order_history", excluded, keys, null);

        assertEquals(named ? "UPDATE order_history SET status = :status WHERE id = :id" : "UPDATE order_history SET status = ? WHERE id = ?", sql);
        Mockito.verify(connection).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void updateRetainsCompositeKeyOrderWhileReadingMetadata(final boolean named) throws SQLException {
        final List<String> keys = new ArrayList<>(List.of("createdAt", "id", "created_at", "id", "created_at"));
        when(resultSet.getMetaData()).thenAnswer(invocation -> {
            keys.clear();
            return resultSetMetaData;
        });

        final String sql = named ? JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", null, keys, "status <> 'old'")
                : JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, keys, "status <> 'old'");

        assertEquals(named ? "UPDATE order_history SET status = :status WHERE created_at = :createdAt AND id = :id AND (status <> 'old')"
                : "UPDATE order_history SET status = ? WHERE created_at = ? AND id = ? AND (status <> 'old')", sql);
        Mockito.verify(connection, Mockito.never()).close();
    }

    @Test
    void selectAndInsertCaptureExclusionsBeforeTheMetadataProbe() throws SQLException {
        final List<String> excluded = new ArrayList<>(List.of("createdAt"));
        when(preparedStatement.executeQuery()).thenAnswer(invocation -> {
            excluded.clear();
            return resultSet;
        });

        assertEquals("SELECT id, status FROM order_history", JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history", excluded, null));
        excluded.add("createdAt");
        assertEquals("INSERT INTO order_history(id, status) VALUES (?, ?)", JdbcCodeGenerationUtil.generateInsertSql(connection, "order_history", excluded));
        excluded.add("createdAt");
        assertEquals("INSERT INTO order_history(id, status) VALUES (:id, :status)",
                JdbcCodeGenerationUtil.generateNamedInsertSql(connection, "order_history", excluded));
    }

    @Test
    void generateSql_connectionOverloadsIncludeAllColumnsAndLeaveConnectionOpen() throws SQLException {
        assertEquals("SELECT id, created_at, status FROM order_history", JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history"));
        assertEquals("INSERT INTO order_history(id, created_at, status) VALUES (?, ?, ?)",
                JdbcCodeGenerationUtil.generateInsertSql(connection, "order_history"));

        Mockito.verify(preparedStatement, Mockito.times(2)).close();
        Mockito.verify(connection, Mockito.never()).close();
    }

    @Test
    void generateSelectSql_escapesQuotedMetadataLabelsAndPreservesQualifiedTableParts() throws SQLException {
        when(connection.prepareStatement("SELECT * FROM app.`order-items` WHERE 1 > 2")).thenReturn(preparedStatement);
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("created`at");

        try (var policy = Mockito.mockStatic(SqlIdentifierUtil.class, Mockito.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
            assertEquals("SELECT `id`, `created``at`, `status` FROM app.`order-items`",
                    JdbcCodeGenerationUtil.generateSelectSql(connection, "app.\"order-items\""));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "app..orders"));
            Mockito.verify(connection).prepareStatement(ArgumentMatchers.anyString());
            Mockito.verify(resultSet).close();
            Mockito.verify(preparedStatement).close();
        }
    }

    @Test
    void renderColumnLabel_rejectsNamesThatWouldChangeWhenFoldedByTheDriver() {
        final ProductInfo product = ProductInfo.of("H2", "2");
        assertEquals("ORDER_ID", JdbcCodeGenerationUtil.renderColumnLabel("ORDER_ID", product, 1));
        assertEquals("order_id", JdbcCodeGenerationUtil.renderColumnLabel("order_id", product, -1));
        assertEquals("orderId", JdbcCodeGenerationUtil.renderColumnLabel("orderId", product, 0));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.renderColumnLabel("orderId", product, 1));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.renderColumnLabel("ORDER_ID", product, -1));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.renderColumnLabel(null, product, 1));
    }

    @ParameterizedTest
    @ValueSource(strings = { "--", "#", "//" })
    public void additionalConditionEndingInLineCommentKeepsClosingParenthesis(final String marker) {
        final String condition = "status = 'OPEN' " + marker + " only open records";
        assertEquals("UPDATE order_history SET status = ? WHERE id = ? AND (" + condition + "\n)",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", List.of("created_at"), List.of("id"), condition));
        assertEquals("UPDATE order_history SET status = :status WHERE id = :id AND (" + condition + "\n)",
                JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", List.of("created_at"), List.of("id"), condition));
    }

    @ParameterizedTest
    @ValueSource(strings = { "\r\n", "\n" })
    public void additionalConditionWithAnEarlierCommentKeepsItsFormatting(final String lineBreak) {
        final String condition = "status = 'OPEN' -- open" + lineBreak + "OR status = 'READY'";
        assertEquals("UPDATE order_history SET status = ? WHERE id = ? AND (" + condition + ")",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", List.of("created_at"), List.of("id"), condition));
    }

    @ParameterizedTest
    @ValueSource(strings = { "\r", "\rOR status = 'READY'" })
    public void aBareCarriageReturnMayStillBePartOfTheComment(final String suffix) {
        final String condition = "status = 'OPEN' -- open" + suffix;
        assertEquals("UPDATE order_history SET status = ? WHERE id = ? AND (" + condition + "\n)",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", List.of("created_at"), List.of("id"), condition));
        assertEquals("UPDATE order_history SET status = :status WHERE id = :id AND (" + condition + "\n)",
                JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", List.of("created_at"), List.of("id"), condition));
    }

    @Test
    public void testGenerateSelectSql_WithExcludedColumns() {
        String sql = JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history", List.of("createdAt"), "status = 'OPEN'");

        assertEquals("SELECT id, status FROM order_history WHERE status = 'OPEN'", sql);
    }

    // The documented camelCase form of column pos_x_y is "posXY", but camelCase conversion is not idempotent
    // (toCamelCase("posXY") is "posXy"), so excluding "posXY" used to leave the column in every generated statement.
    @Test
    public void testExcludedColumnsMatchCamelCaseFormThatIsNotStableUnderConversion() throws SQLException {
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("pos_x_y");
        final List<String> excluded = List.of("posXY");

        assertEquals("SELECT id, status FROM order_history", JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history", excluded, null));
        assertEquals("INSERT INTO order_history(id, status) VALUES (?, ?)", JdbcCodeGenerationUtil.generateInsertSql(connection, "order_history", excluded));
        assertEquals("INSERT INTO order_history(id, status) VALUES (:id, :status)",
                JdbcCodeGenerationUtil.generateNamedInsertSql(connection, "order_history", excluded));
        assertEquals("UPDATE order_history SET status = ? WHERE id = ?",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", excluded, List.of("id"), null));
        assertEquals("UPDATE order_history SET status = :status WHERE id = :id",
                JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", excluded, List.of("id"), null));

        // The raw column name keeps working.
        assertEquals("SELECT id, status FROM order_history", JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history", List.of("pos_x_y"), null));
    }

    // Test generateSelectSql with DataSource (basic overload)
    @Test
    public void testGenerateSelectSql_WithDataSource() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        String sql = JdbcCodeGenerationUtil.generateSelectSql(dataSource, "order_history");
        assertNotNull(sql);
        assertTrue(sql.startsWith("SELECT"));
    }

    // generateSelectSql(DataSource, tableName, excludedColumns, whereClause) - line 940
    @Test
    public void testGenerateSelectSql_DataSource_WithExcludedColumnsAndWhere() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String sql = JdbcCodeGenerationUtil.generateSelectSql(dataSource, "order_history", Arrays.asList("status"), "id > 0");
        assertNotNull(sql);
        assertTrue(sql.startsWith("SELECT"));
    }

    @Test
    public void testGenerateSelectSql_RejectsSpecialTableNameBeforeMetadataQuery() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "order-history"));

        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        Mockito.verify(connection, Mockito.never()).prepareStatement(ArgumentMatchers.anyString());
        Mockito.verify(databaseMetaData, Mockito.never()).getIdentifierQuoteString();
    }

    @Test
    public void testGenerateSelectSql_RejectsDecodedMetadataLabelContainingDot() throws SQLException {
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("user.name");

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history"));

        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        Mockito.verify(preparedStatement).close();
        Mockito.verify(resultSet).close();
        Mockito.verify(databaseMetaData, Mockito.never()).getIdentifierQuoteString();
    }

    @Test
    public void testGenerateSelectSql_RejectsQualifiedSpecialTableName() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "sales.order-history"));

        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        Mockito.verify(connection, Mockito.never()).prepareStatement(ArgumentMatchers.anyString());
        Mockito.verify(databaseMetaData, Mockito.never()).getIdentifierQuoteString();
    }

    @Test
    public void testGenerateSelectSql_RejectsQuotedDotsWithinSingleIdentifier() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "\"sales.data\""));

        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        Mockito.verify(connection, Mockito.never()).prepareStatement(ArgumentMatchers.anyString());
        Mockito.verify(databaseMetaData, Mockito.never()).getIdentifierQuoteString();
    }

    @Test
    public void testGenerateSelectSql_RejectsExplicitDelimiterOnSimpleQualifiedPart() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "sales.\"events\""));

        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        Mockito.verify(connection, Mockito.never()).prepareStatement(ArgumentMatchers.anyString());
        Mockito.verify(databaseMetaData, Mockito.never()).getIdentifierQuoteString();
    }

    @Test
    public void testGenerateSelectSql_RejectsSinglePartIdentifierStartingWithDigit() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "123abc"));

        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        Mockito.verify(connection, Mockito.never()).prepareStatement(ArgumentMatchers.anyString());
        Mockito.verify(databaseMetaData, Mockito.never()).getIdentifierQuoteString();
    }

    @Test
    public void testGenerateSelectSql_RejectsEmbeddedBacktickInColumnName() throws SQLException {
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("we`ird");

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history"));

        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        Mockito.verify(preparedStatement).close();
        Mockito.verify(resultSet).close();
        Mockito.verify(databaseMetaData, Mockito.never()).getIdentifierQuoteString();
    }

    @Test
    public void testGenerateSelectSql_RejectsEmbeddedDoubleQuoteInColumnName() throws SQLException {
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("we\"ird");

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history"));

        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        Mockito.verify(preparedStatement).close();
        Mockito.verify(resultSet).close();
        Mockito.verify(databaseMetaData, Mockito.never()).getIdentifierQuoteString();
    }

    // A whitespace-only whereClause used to be appended verbatim, producing unparseable SQL such as
    // "UPDATE order_history SET ... WHERE   ". It is now treated like null/empty and omitted.
    @Test
    public void testGenerateSelectSql_BlankWhereClauseIsOmitted() {
        assertEquals("SELECT id, created_at, status FROM order_history", JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history", null, "   "));
        assertEquals("SELECT id, created_at, status FROM order_history", JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history", null, "\t\n"));
    }

    // Excluding every column must fail fast with IllegalArgumentException instead of emitting malformed SQL
    // (mirrors the existing guard in the UPDATE family).
    @Test
    public void testGenerateSelectSql_AllColumnsExcluded_Throws() {
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history", List.of("id", "created_at", "status"), null));
    }

    @Test
    public void testGenerateSelectSql_DataSourceWrapsSQLException() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("connection failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(dataSource, "demo"));
    }

    // Tests for SQL generation methods that wrap SQLException into UncheckedSQLException
    // (DataSource overloads — covers catch blocks at lines 958-959, 1026-1027, 1087-1088,
    // 1155-1156, 1218-1219, 1287-1288, 1348-1349, 1424-1425, 1496-1497, 1524-1525,
    // 1589-1590, 1660-1661).

    @Test
    public void testGenerateSelectSql_DataSourceWithExcluded_WrapsSQLException() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("ds failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(ds, "t", List.of("x"), "id = 1"));
    }

    @Test
    public void testGenerateSelectSql_Connection_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(conn, "t"));
    }

    @Test
    public void testGenerateSelectSql_ConnectionWithExcluded_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(conn, "t", List.of("x"), null));
    }

    @Test
    public void testGenerateInsertSql_WithExcludedColumns() {
        String sql = JdbcCodeGenerationUtil.generateInsertSql(connection, "order_history", List.of("status"));

        assertEquals("INSERT INTO order_history(id, created_at) VALUES (?, ?)", sql);
    }

    // Test generateInsertSql with DataSource
    @Test
    public void testGenerateInsertSql_WithDataSource() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        String sql = JdbcCodeGenerationUtil.generateInsertSql(dataSource, "order_history");
        assertNotNull(sql);
        assertTrue(sql.startsWith("INSERT"));
    }

    // generateInsertSql(DataSource, tableName, excludedColumns) - line 1069
    @Test
    public void testGenerateInsertSql_DataSource_WithExcludedColumns() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String sql = JdbcCodeGenerationUtil.generateInsertSql(dataSource, "order_history", Arrays.asList("id"));
        assertNotNull(sql);
        assertTrue(sql.startsWith("INSERT"));
    }

    @Test
    public void testGenerateInsertSql_RejectsSpecialTableNameBeforeMetadataQuery() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateInsertSql(connection, "order-history"));

        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        Mockito.verify(connection, Mockito.never()).prepareStatement(ArgumentMatchers.anyString());
        Mockito.verify(databaseMetaData, Mockito.never()).getIdentifierQuoteString();
    }

    @Test
    public void testGenerateInsertSql_AllColumnsExcluded_Throws() {
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateInsertSql(connection, "order_history", List.of("id", "created_at", "status")));
    }

    @Test
    public void testGenerateInsertSql_DataSource_WrapsSQLException() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("ds failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(ds, "t"));
    }

    @Test
    public void testGenerateInsertSql_DataSourceWithExcluded_WrapsSQLException() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("ds failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(ds, "t", List.of("x")));
    }

    @Test
    public void testGenerateInsertSql_Connection_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(conn, "t"));
    }

    @Test
    public void testGenerateInsertSql_ConnectionWithExcluded_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(conn, "t", List.of("x")));
    }

    // generateNamedInsertSql(DataSource, tableName) - line 1138
    @Test
    public void testGenerateNamedInsertSql_DataSource() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String sql = JdbcCodeGenerationUtil.generateNamedInsertSql(dataSource, "order_history");
        assertNotNull(sql);
        assertTrue(sql.startsWith("INSERT"));
    }

    // generateNamedInsertSql(Connection, tableName) - line 1164
    @Test
    public void testGenerateNamedInsertSql_Connection() throws SQLException {
        String sql = JdbcCodeGenerationUtil.generateNamedInsertSql(connection, "order_history");
        assertNotNull(sql);
        assertTrue(sql.startsWith("INSERT"));
    }

    // generateNamedInsertSql(DataSource, tableName, excludedColumns) - line 1200
    @Test
    public void testGenerateNamedInsertSql_DataSource_WithExcludedColumns() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String sql = JdbcCodeGenerationUtil.generateNamedInsertSql(dataSource, "order_history", Arrays.asList("id"));
        assertNotNull(sql);
        assertTrue(sql.startsWith("INSERT"));
    }

    // generateNamedInsertSql(Connection, tableName, excludedColumns) - line 1231
    @Test
    public void testGenerateNamedInsertSql_Connection_WithExcludedColumns() throws SQLException {
        String sql = JdbcCodeGenerationUtil.generateNamedInsertSql(connection, "order_history", Arrays.asList("id"));
        assertNotNull(sql);
        assertTrue(sql.startsWith("INSERT"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "123value", "$value", "user$code" })
    public void testGenerateNamedInsertSql_InvalidParameterName_Throws(final String column) throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(1);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn(column);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateNamedInsertSql(connection, "order_history"));
        assertTrue(failure.getMessage().contains("valid named parameter"), failure.getMessage());
    }

    // A stored label whose case would change cannot be emitted unquoted without changing its identity.
    @Test
    public void testGenerateSqlRejectsLabelsWhoseCaseWouldBeFolded_LowerCaseDatabase() throws SQLException {
        when(databaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(databaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("createdAt");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("STATUS");

        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(connection, "order_history"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "id"));
        assertEquals("SELECT id FROM order_history",
                JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history", List.of("createdAt", "STATUS"), null));
        Mockito.verify(databaseMetaData, Mockito.never()).getIdentifierQuoteString();
    }

    // With lower_case_table_names=1 the drivers report lower-case storage, which applies to table names only.
    @ParameterizedTest
    @ValueSource(strings = { "MySQL", "MariaDB" })
    void mixedCaseColumnsAreAcceptedWhenMySqlStoresTableNamesInLowerCase(final String product) throws SQLException {
        when(databaseMetaData.getDatabaseProductName()).thenReturn(product);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("createdAt");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("STATUS");

        assertEquals("SELECT id, createdAt, STATUS FROM order_history", JdbcCodeGenerationUtil.generateSelectSql(connection, "order_history"));
        assertEquals("INSERT INTO order_history(id, createdAt, STATUS) VALUES (?, ?, ?)",
                JdbcCodeGenerationUtil.generateInsertSql(connection, "order_history"));
        assertEquals("UPDATE order_history SET id = :id, STATUS = :status WHERE createdAt = :createdAt",
                JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", "createdAt"));
    }

    @Test
    public void testGenerateNamedInsertSql_AllColumnsExcluded_Throws() {
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateNamedInsertSql(connection, "order_history", List.of("id", "created_at", "status")));
    }

    @Test
    public void testGenerateNamedInsertSql_CollidingParameterNames_Throws() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(2);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("user_id");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("userId");

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateNamedInsertSql(connection, "order_history"));
        assertTrue(failure.getMessage().contains("both map to named parameter"), failure.getMessage());
    }

    @Test
    public void testGenerateNamedInsertSql_DataSource_WrapsSQLException() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("ds failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(ds, "t"));
    }

    @Test
    public void testGenerateNamedInsertSql_DataSourceWithExcluded_WrapsSQLException() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("ds failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(ds, "t", List.of("x")));
    }

    @Test
    public void testGenerateNamedInsertSql_Connection_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(conn, "t"));
    }

    @Test
    public void testGenerateNamedInsertSql_ConnectionWithExcluded_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(conn, "t", List.of("x")));
    }

    @Test
    public void testGenerateUpdateSql_ResolvesCamelCaseKeyToActualColumn() {
        final String sql = JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "createdAt");

        assertEquals("UPDATE order_history SET id = ?, status = ? WHERE created_at = ?", sql);
    }

    // generateUpdateSql(DataSource, tableName) - line 1270
    @Test
    public void testGenerateUpdateSql_DataSource() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String sql = JdbcCodeGenerationUtil.generateUpdateSql(dataSource, "order_history");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
    }

    // generateUpdateSql(Connection, tableName) - line 1298
    @Test
    public void testGenerateUpdateSql_Connection() throws SQLException {
        String sql = JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
    }

    // generateUpdateSql(DataSource, tableName, keyColumnName) - line 1331
    @Test
    public void testGenerateUpdateSql_DataSource_WithKeyColumn() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String sql = JdbcCodeGenerationUtil.generateUpdateSql(dataSource, "order_history", "id");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
    }

    // generateUpdateSql(Connection, tableName, keyColumnName) - line 1357
    @Test
    public void testGenerateUpdateSql_Connection_WithKeyColumn() throws SQLException {
        String sql = JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "id");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
    }

    // generateUpdateSql(DataSource, tableName, excludedColumnNames, keyColumnNames, whereClause) - line 1420
    @Test
    public void testGenerateUpdateSql_DataSource_WithExcludedColumnsAndWhere() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String sql = JdbcCodeGenerationUtil.generateUpdateSql(dataSource, "order_history", Arrays.asList("created_at"), Arrays.asList("id"), "status = 'OPEN'");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
        assertTrue(sql.contains("WHERE"));
    }

    // generateUpdateSql(Connection, tableName, excludedColumnNames, keyColumnNames, whereClause) - line 1460
    @Test
    public void testGenerateUpdateSql_Connection_WithExcludedColumnsAndWhere() throws SQLException {
        String sql = JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", Arrays.asList("created_at"), Arrays.asList("id"), "status = 'OPEN'");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
        assertTrue(sql.contains("WHERE"));
    }

    // generateUpdateSql with whereClause only (no keyColumnNames) — L1501
    @Test
    public void testGenerateUpdateSql_WithWhereClauseOnly_NoKeyColumns() throws SQLException {
        final String sql = JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, null, "status = 'OPEN'");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
        assertTrue(sql.contains("WHERE status = 'OPEN'"));
    }

    // A resolved key column is removed from the SET clause by its exact label, as in the single-key overload. Removing it
    // after camelCase normalization silently dropped a distinct column ("userId" for key "user_id") from the SET clause.
    @Test
    public void testGenerateUpdateSql_KeyColumnsRemovedFromSetByExactLabel() throws SQLException {
        when(databaseMetaData.storesUpperCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(false);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("user_id");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("userId");

        assertEquals("UPDATE order_history SET userId = ?, status = ? WHERE user_id = ?",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, List.of("user_id"), null));
        assertEquals(JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "user_id") + " AND (status = 'OPEN')",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, List.of("user_id"), "status = 'OPEN'"));

        // Named form: the kept "userId" column and the key "user_id" both map to :userId, rejected like the single-key overload.
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", "user_id"));
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", null, List.of("user_id"), null));
    }

    @Test
    public void testGenerateUpdateSql_BlankWhereClauseIsOmitted() {
        assertEquals("UPDATE order_history SET id = ?, created_at = ?, status = ?",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, null, "   "));
        assertEquals("UPDATE order_history SET created_at = ?, status = ? WHERE id = ?",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, List.of("id"), " \t "));
    }

    @Test
    public void testGenerateUpdateSql_DataSource_WrapsSQLException() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("ds failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(ds, "t"));
    }

    @Test
    public void testGenerateUpdateSql_DataSourceWithKey_WrapsSQLException() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("ds failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(ds, "t", "id"));
    }

    @Test
    public void testGenerateUpdateSql_DataSourceWithExcludedAndKeys_WrapsSQLException() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("ds failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(ds, "t", List.of("x"), List.of("id"), null));
    }

    @Test
    public void testGenerateUpdateSql_Connection_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(conn, "t"));
    }

    @Test
    public void testGenerateUpdateSql_ConnectionWithKey_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(conn, "t", "id"));
    }

    @Test
    public void testGenerateUpdateSql_ConnectionWithExcludedAndKeys_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(conn, "t", List.of("x"), List.of("id"), null));
    }

    @Test
    public void testGenerateUpdateSql_AllColumnsExcludedFromSet_Throws() throws SQLException {
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, List.of("id", "createdAt", "status"), null));
    }

    @Test
    public void testGenerateUpdateSql_SingleKeyOnlyColumn_Throws() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(1);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("id");

        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "id"));
    }

    // resolveKeyColumnNames exact-match preference & case-insensitive ambiguity: when two metadata labels are case
    // variants ("USER_ID" / "user_id"), an exact-case key resolves unambiguously, while a different-case key ("User_Id")
    // matches both case-insensitively and must be rejected as ambiguous.
    @Test
    @Tag("2025")
    public void testGenerateUpdateSql_KeyColumnMatchesTwoCaseVariantLabels_AmbiguousThrows() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(3);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("USER_ID");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("user_id");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("status");

        final String exactSql = JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "user_id");
        assertTrue(exactSql.endsWith(" WHERE user_id = ?"), () -> "unexpected SQL: " + exactSql);

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "User_Id"));

        assertTrue(thrown.getMessage().contains("Ambiguous key column"), () -> "unexpected message: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("User_Id"), () -> "unexpected message: " + thrown.getMessage());
    }

    // generateNamedUpdateSql(DataSource, tableName) - line 1507
    @Test
    public void testGenerateNamedUpdateSql_DataSource() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String sql = JdbcCodeGenerationUtil.generateNamedUpdateSql(dataSource, "order_history");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
    }

    // generateNamedUpdateSql(Connection, tableName) - line 1536
    @Test
    public void testGenerateNamedUpdateSql_Connection() throws SQLException {
        String sql = JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
    }

    // generateNamedUpdateSql(DataSource, tableName, keyColumnName) - line 1572
    @Test
    public void testGenerateNamedUpdateSql_DataSource_WithKeyColumn() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String sql = JdbcCodeGenerationUtil.generateNamedUpdateSql(dataSource, "order_history", "id");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
    }

    // generateNamedUpdateSql(Connection, tableName, keyColumnName) - line 1598
    @Test
    public void testGenerateNamedUpdateSql_Connection_WithKeyColumn() throws SQLException {
        String sql = JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", "id");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
    }

    // generateNamedUpdateSql(DataSource, tableName, excludedColumnNames, keyColumnNames, whereClause) - line 1656
    @Test
    public void testGenerateNamedUpdateSql_DataSource_WithExcludedColumnsAndWhere() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String sql = JdbcCodeGenerationUtil.generateNamedUpdateSql(dataSource, "order_history", Arrays.asList("created_at"), Arrays.asList("id"),
                "status = 'OPEN'");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
        assertTrue(sql.contains(":"));
        assertTrue(sql.contains("WHERE"));
    }

    // generateNamedUpdateSql(Connection, tableName, excludedColumnNames, keyColumnNames, whereClause) - line 1696
    @Test
    public void testGenerateNamedUpdateSql_Connection_WithExcludedColumnsAndWhere() throws SQLException {
        String sql = JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", Arrays.asList("created_at"), Arrays.asList("id"),
                "status = 'OPEN'");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
        assertTrue(sql.contains(":"));
        assertTrue(sql.contains("WHERE"));
    }

    // generateNamedUpdateSql with whereClause only (no keyColumnNames) — L1737
    @Test
    public void testGenerateNamedUpdateSql_WithWhereClauseOnly_NoKeyColumns() throws SQLException {
        final String sql = JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", null, null, "status = 'OPEN'");
        assertNotNull(sql);
        assertTrue(sql.startsWith("UPDATE"));
        assertTrue(sql.contains("WHERE status = 'OPEN'"));
    }

    @Test
    public void testGenerateNamedUpdateSql_BlankWhereClauseIsOmitted() {
        assertEquals("UPDATE order_history SET id = :id, created_at = :createdAt, status = :status",
                JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", null, null, "   "));
        assertEquals("UPDATE order_history SET created_at = :createdAt, status = :status WHERE id = :id",
                JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", null, List.of("id"), " \t "));
    }

    @Test
    public void testGenerateNamedUpdateSql_MissingKeyColumn_Throws() {
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", "missingKey"));
    }

    @Test
    public void testGenerateNamedUpdateSql_DataSource_WrapsSQLException() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("ds failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "t"));
    }

    @Test
    public void testGenerateNamedUpdateSql_DataSourceWithKey_WrapsSQLException() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("ds failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "t", "id"));
    }

    @Test
    public void testGenerateNamedUpdateSql_DataSourceWithExcludedAndKeys_WrapsSQLException() throws SQLException {
        final DataSource ds = Mockito.mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("ds failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "t", List.of("x"), List.of("id"), null));
    }

    @Test
    public void testGenerateNamedUpdateSql_Connection_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(conn, "t"));
    }

    @Test
    public void testGenerateNamedUpdateSql_ConnectionWithKey_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(conn, "t", "id"));
    }

    @Test
    public void testGenerateNamedUpdateSql_ConnectionWithExcludedAndKeys_WrapsSQLException() throws SQLException {
        final Connection conn = mockConnectionThatThrowsOnExecuteQuery();
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(conn, "t", List.of("x"), List.of("id"), null));
    }

    @Test
    public void testGenerateNamedUpdateSql_AllColumnsExcludedFromSet_Throws() throws SQLException {
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", null, List.of("id", "createdAt", "status"), null));
    }

    @Test
    public void testGenerateNamedUpdateSql_SingleKeyOnlyColumn_Throws() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(1);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("id");

        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", "id"));
    }

    // resolveKeyColumnNames camelCase-match ambiguity branch: the requested key "user-id" exact-matches
    // no metadata label, but its camelCase normalization "userId" matches BOTH "user_id" and "userId",
    // so the fallback resolution must be rejected as ambiguous (naming both candidate columns).
    @Test
    @Tag("2025")
    public void testGenerateNamedUpdateSql_CamelCaseKeyMatchesTwoDistinctLabels_AmbiguousThrows() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(3);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("user_id");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("userId");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("status");

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "order_history", "user-id"));

        assertTrue(thrown.getMessage().contains("Ambiguous key column"), () -> "unexpected message: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("matches both"), () -> "unexpected message: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("user_id"), () -> "unexpected message: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains("userId"), () -> "unexpected message: " + thrown.getMessage());
    }

    @Test
    void resolveKeyColumnNames_prefersExactMatchOverCaseVariant() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(3);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("USER_ID");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("user_id");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("status");

        assertEquals("UPDATE order_history SET USER_ID = ?, status = ? WHERE user_id = ?",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "user_id"));
        assertEquals("UPDATE order_history SET user_id = ?, status = ? WHERE USER_ID = ?",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "USER_ID"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "User_Id"))
                .getMessage()
                .contains("Ambiguous key column"));
    }

    @Test
    void generateSelectAndInsertSql_rejectInvalidTableNamesBeforeConnectionAccess() {
        final Connection unusedConn = mock(Connection.class);

        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(unusedConn, "order"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(unusedConn, "order", null, null));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(unusedConn, "order"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(unusedConn, "order", null));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(unusedConn, "order"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(unusedConn, "order", null));

        verifyNoInteractions(unusedConn);
    }

    @Test
    void emptyCamelCaseNormalizationDoesNotMatchOrExcludeUnderscoreColumns() throws SQLException {
        when(connection.prepareStatement("SELECT * FROM t WHERE 1 > 2")).thenReturn(preparedStatement);
        when(resultSetMetaData.getColumnCount()).thenReturn(2);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("_");
        when(resultSetMetaData.getColumnName(1)).thenReturn("_");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("name");
        when(resultSetMetaData.getColumnName(2)).thenReturn("name");

        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "t", "---"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "t", "__"));
        assertEquals("UPDATE t SET name = ? WHERE _ = ?", JdbcCodeGenerationUtil.generateUpdateSql(connection, "t", "_"));
        assertEquals("SELECT _, name FROM t", JdbcCodeGenerationUtil.generateSelectSql(connection, "t", List.of(""), null));
        assertEquals("SELECT _, name FROM t", JdbcCodeGenerationUtil.generateSelectSql(connection, "t", List.of("   "), null));
    }

    @Test
    void namedParametersRejectEmptyAndIdentifierIgnorableCodePoints() throws SQLException {
        when(connection.prepareStatement("SELECT * FROM t WHERE 1 > 2")).thenReturn(preparedStatement);
        when(resultSetMetaData.getColumnCount()).thenReturn(1);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("a\u00ADb");
        when(resultSetMetaData.getColumnName(1)).thenReturn("a\u00ADb");
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "t"));

        when(resultSetMetaData.getColumnLabel(1)).thenReturn("_");
        when(resultSetMetaData.getColumnName(1)).thenReturn("_");
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "t"));
    }

    // Tests for the Connection-based catch blocks (lines 930-931, 1001-1002, 1060-1061,
    // 1130-1131, 1190-1191, 1261-1262, 1323-1324, 1385-1386, 1496-1497, 1564-1565,
    // 1626-1627, 1736-1737) — triggered when the inner JDBC operation throws SQLException.

    private Connection mockConnectionThatThrowsOnExecuteQuery() throws SQLException {
        final Connection conn = Mockito.mock(Connection.class);
        final DatabaseMetaData md = Mockito.mock(DatabaseMetaData.class);
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);

        when(conn.getMetaData()).thenReturn(md);
        when(md.getDatabaseProductName()).thenReturn("MySQL");
        when(md.getIdentifierQuoteString()).thenReturn("`");
        when(md.getDatabaseProductVersion()).thenReturn("8.0");
        when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenThrow(new SQLException("execute failed"));
        return conn;
    }

    @Test
    void generateUpdateSql_whereClauseTrailingLineCommentEdgeCases() {
        assertEquals("UPDATE order_history SET created_at = ?, status = ? WHERE id = ? AND (-)",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, List.of("id"), "-"));
        assertEquals("UPDATE order_history SET created_at = ?, status = ? WHERE id = ? AND (/)",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, List.of("id"), "/"));
        assertEquals("UPDATE order_history SET created_at = ?, status = ? WHERE id = ? AND (a - b / c)",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, List.of("id"), "a - b / c"));
        assertEquals("UPDATE order_history SET created_at = ?, status = ? WHERE id = ? AND (status = 'A' // comment\n)",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, List.of("id"), "status = 'A' // comment"));
        assertEquals("UPDATE order_history SET created_at = ?, status = ? WHERE id = ? AND (status = 'A' # comment\n)",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, List.of("id"), "status = 'A' # comment"));
    }

    @Test
    void namedParametersAllowDuplicateIdenticalColumnLabels() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(3);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("status");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("status");

        assertEquals("INSERT INTO order_history(id, status, status) VALUES (:id, :status, :status)",
                JdbcCodeGenerationUtil.generateNamedInsertSql(connection, "order_history"));
    }

    @Test
    void resolveKeyColumnNames_handlesDuplicateColumnsAndMultipleCamelCaseKeys() throws SQLException {
        // Duplicate exact column names are not ambiguous for case-insensitive or camelCase matching.
        when(resultSetMetaData.getColumnCount()).thenReturn(4);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("USER_ID");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("USER_ID");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("tenant_id");
        when(resultSetMetaData.getColumnLabel(4)).thenReturn("status");

        assertEquals("UPDATE order_history SET tenant_id = ?, status = ? WHERE USER_ID = ?",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "user_id"));

        when(resultSetMetaData.getColumnCount()).thenReturn(4);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("user_id");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("user_id");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("tenant_id");
        when(resultSetMetaData.getColumnLabel(4)).thenReturn("status");

        assertEquals("UPDATE order_history SET status = ? WHERE user_id = ? AND tenant_id = ?",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", null, List.of("userId", "tenantId"), null));
    }
}
