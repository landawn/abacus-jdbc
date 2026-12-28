package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLWarning;
import java.sql.SQLXML;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Struct;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executor;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.ConnectionProxy;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.Throwables;

class DataTransferCopyTest extends DataTransferUtilTestSupport {

    @Test
    public void copyRejectsReusingTheSourceStatementBeforeExecutingIt() {
        final PreparedStatement statement = mock(PreparedStatement.class);

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyFrom(statement).to(statement));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(statement, statement, 10, 0, (query, row) -> query.setInt(1, row.getInt(1))));
        verifyNoInteractions(statement);
    }

    @Test
    public void testCopyColumnsAreValidatedBeforeBatchSizeAndDatabaseAccess() {
        final Connection source = mock(Connection.class);
        final Connection target = mock(Connection.class);
        final DataSource sourceDataSource = mock(DataSource.class);
        final DataSource targetDataSource = mock(DataSource.class);

        assertTrue(assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(source, target, "users", "users", List.of("schema.id"), 0))
                .getMessage()
                .contains("columnName"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.copy(sourceDataSource, targetDataSource, "users", "users", List.of("schema.id"), 0)).getMessage()
                        .contains("columnName"));
        verifyNoInteractions(source, target, sourceDataSource, targetDataSource);
    }

    // Tests for copy methods

    @Test
    public void testCopyBetweenDataSourcesSameTable() throws SQLException {
        // Setup
        DataSource targetDataSource = mock(DataSource.class);
        Connection targetConnection = mock(Connection.class);
        DatabaseMetaData targetDatabaseMetaData = mock(DatabaseMetaData.class);
        PreparedStatement targetPreparedStatement = mock(PreparedStatement.class);

        when(targetDataSource.getConnection()).thenReturn(targetConnection);
        when(targetConnection.getMetaData()).thenReturn(targetDatabaseMetaData);
        when(targetDatabaseMetaData.getDatabaseProductName()).thenReturn("MySQL");
        when(targetDatabaseMetaData.getIdentifierQuoteString()).thenReturn("`");
        when(targetDatabaseMetaData.getDatabaseProductVersion()).thenReturn("8");
        when(targetConnection.prepareStatement(anyString())).thenReturn(targetPreparedStatement);
        when(targetPreparedStatement.executeQuery()).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("value");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(targetPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        // Execute
        long result = DataTransferUtil.copy(mockDataSource, targetDataSource, "test_table");

        // Verify
        assertEquals(1, result);
        verify(mockDataSource).getConnection();
        verify(targetDataSource).getConnection();
        verify(mockConnection).close();
        verify(targetConnection).close();
    }

    @Test
    public void testCopyBetweenDataSourcesDifferentTables() throws SQLException {
        // Setup
        DataSource targetDataSource = mock(DataSource.class);
        Connection targetConnection = mock(Connection.class);
        DatabaseMetaData targetDatabaseMetaData = mock(DatabaseMetaData.class);
        PreparedStatement targetPreparedStatement = mock(PreparedStatement.class);

        when(targetDataSource.getConnection()).thenReturn(targetConnection);
        when(targetConnection.getMetaData()).thenReturn(targetDatabaseMetaData);
        when(targetDatabaseMetaData.getDatabaseProductName()).thenReturn("MySQL");
        when(targetDatabaseMetaData.getIdentifierQuoteString()).thenReturn("`");
        when(targetDatabaseMetaData.getDatabaseProductVersion()).thenReturn("8");
        when(targetConnection.prepareStatement(anyString())).thenReturn(targetPreparedStatement);
        when(targetPreparedStatement.executeQuery()).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("value");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(targetPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        // Execute
        long result = DataTransferUtil.copy(mockDataSource, targetDataSource, "source_table", "target_table");

        // Verify
        assertEquals(2, result);
    }

    @Test
    public void testCopyBetweenDataSourcesLeavesGeneratedInsertUnquotedAcrossDialects() throws SQLException {
        final DataSource targetDataSource = mock(DataSource.class);
        final Connection targetConnection = mock(Connection.class);
        final DatabaseMetaData targetDatabaseMetaData = mock(DatabaseMetaData.class);
        final PreparedStatement targetPreparedStatement = mock(PreparedStatement.class);
        final ResultSet targetResultSet = mock(ResultSet.class);
        final ResultSetMetaData targetResultSetMetaData = mock(ResultSetMetaData.class);

        when(targetDataSource.getConnection()).thenReturn(targetConnection);
        when(targetConnection.getMetaData()).thenReturn(targetDatabaseMetaData);
        when(targetDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(targetDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(targetDatabaseMetaData.getDatabaseProductVersion()).thenReturn("16");
        when(targetConnection.prepareStatement(anyString())).thenReturn(targetPreparedStatement);
        when(targetPreparedStatement.executeQuery()).thenReturn(targetResultSet);
        when(targetPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });
        when(targetResultSet.getMetaData()).thenReturn(targetResultSetMetaData);
        when(targetResultSetMetaData.getColumnCount()).thenReturn(1);
        when(targetResultSetMetaData.getColumnLabel(1)).thenReturn("created_date");

        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("value");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("created_date");

        final long result = DataTransferUtil.copy(mockDataSource, targetDataSource, "source_table", "target_table");

        assertEquals(1, result);
        verify(targetConnection).prepareStatement("INSERT INTO target_table(created_date) VALUES (?)");
        verify(targetConnection, never()).prepareStatement("INSERT INTO target_table(\"created_date\") VALUES (?)");
        verify(targetConnection, never()).prepareStatement("INSERT INTO target_table(`created_date`) VALUES (?)");
    }

    @Test
    public void testCopyWithSelectedColumns() throws SQLException {
        // Setup
        DataSource targetDataSource = mock(DataSource.class);
        Connection targetConnection = mock(Connection.class);
        DatabaseMetaData targetDatabaseMetaData = mock(DatabaseMetaData.class);
        PreparedStatement targetPreparedStatement = mock(PreparedStatement.class);
        Collection<String> selectColumnNames = Arrays.asList("col1", "col2");

        when(targetDataSource.getConnection()).thenReturn(targetConnection);
        when(targetConnection.getMetaData()).thenReturn(targetDatabaseMetaData);
        when(targetDatabaseMetaData.getDatabaseProductName()).thenReturn("MySQL");
        when(targetDatabaseMetaData.getIdentifierQuoteString()).thenReturn("`");
        when(targetDatabaseMetaData.getDatabaseProductVersion()).thenReturn("8");
        when(targetConnection.prepareStatement(anyString())).thenReturn(targetPreparedStatement);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("value");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(targetPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        // Execute
        long result = DataTransferUtil.copy(mockDataSource, targetDataSource, "source_table", "target_table", selectColumnNames);

        // Verify
        assertEquals(1, result);
    }

    @Test
    public void testCopyWithSelectedColumnsLeavesQualifiedOrdinaryNamesUnquoted() throws SQLException {
        final Connection targetConnection = mock(Connection.class);
        final DatabaseMetaData targetDatabaseMetaData = mock(DatabaseMetaData.class);
        final PreparedStatement targetPreparedStatement = mock(PreparedStatement.class);
        final Collection<String> selectColumnNames = List.of("created_date");

        when(targetConnection.getMetaData()).thenReturn(targetDatabaseMetaData);
        when(targetDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(targetDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(targetDatabaseMetaData.getDatabaseProductVersion()).thenReturn("16");
        when(targetConnection.prepareStatement(anyString())).thenReturn(targetPreparedStatement);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("value");
        when(targetPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        final long result = DataTransferUtil.copy(mockConnection, targetConnection, "sales.source_table", "archive.target_table", selectColumnNames);

        assertEquals(1, result);
        verify(mockConnection).prepareStatement("SELECT created_date FROM sales.source_table", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        verify(targetConnection).prepareStatement("INSERT INTO archive.target_table(created_date) VALUES (?)");
    }

    @Test
    public void testCopyWithCustomSQL() throws SQLException {
        // Setup
        DataSource targetDataSource = mock(DataSource.class);
        Connection targetConnection = mock(Connection.class);
        PreparedStatement targetPreparedStatement = mock(PreparedStatement.class);

        when(targetDataSource.getConnection()).thenReturn(targetConnection);
        when(targetConnection.prepareStatement(anyString())).thenReturn(targetPreparedStatement);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("value");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(targetPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        String selectSql = "SELECT * FROM source WHERE active = true";
        String insertSql = "INSERT INTO target (col1) VALUES (?)";

        // Execute
        long result = DataTransferUtil.copy(mockDataSource, selectSql, targetDataSource, insertSql);

        // Verify
        assertEquals(1, result);
    }

    @Test
    public void testCopyWithCustomStmtSetter() throws SQLException {
        // Setup
        DataSource targetDataSource = mock(DataSource.class);
        Connection targetConnection = mock(Connection.class);
        PreparedStatement targetPreparedStatement = mock(PreparedStatement.class);

        when(targetDataSource.getConnection()).thenReturn(targetConnection);
        when(targetConnection.prepareStatement(anyString())).thenReturn(targetPreparedStatement);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getString(1)).thenReturn("value");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(targetPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> stmtSetter = (pq, rs) -> pq.setString(1, rs.getString(1).toUpperCase());

        String selectSql = "SELECT name FROM source";
        String insertSql = "INSERT INTO target (name_upper) VALUES (?)";

        // Execute
        long result = DataTransferUtil.copy(mockDataSource, selectSql, targetDataSource, insertSql, stmtSetter);

        // Verify
        assertEquals(1, result);
        verify(targetPreparedStatement).setString(1, "VALUE");
    }

    @Test
    public void testCopyBetweenConnections() throws SQLException {
        // Setup
        Connection targetConnection = mock(Connection.class);
        DatabaseMetaData targetDatabaseMetaData = mock(DatabaseMetaData.class);
        PreparedStatement targetPreparedStatement = mock(PreparedStatement.class);

        when(targetConnection.getMetaData()).thenReturn(targetDatabaseMetaData);
        when(targetDatabaseMetaData.getDatabaseProductName()).thenReturn("MySQL");
        when(targetDatabaseMetaData.getIdentifierQuoteString()).thenReturn("`");
        when(targetDatabaseMetaData.getDatabaseProductVersion()).thenReturn("8");
        when(targetConnection.prepareStatement(anyString())).thenReturn(targetPreparedStatement);
        when(targetPreparedStatement.executeQuery()).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("value");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(targetPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        // Execute
        long result = DataTransferUtil.copy(mockConnection, targetConnection, "test_table");

        // Verify
        assertEquals(2, result);
    }

    @Test
    public void testCopyBetweenConnectionsLeavesGeneratedInsertUnquotedAcrossDialects() throws SQLException {
        final Connection targetConnection = mock(Connection.class);
        final DatabaseMetaData targetDatabaseMetaData = mock(DatabaseMetaData.class);
        final PreparedStatement targetPreparedStatement = mock(PreparedStatement.class);
        final ResultSet targetResultSet = mock(ResultSet.class);
        final ResultSetMetaData targetResultSetMetaData = mock(ResultSetMetaData.class);

        when(targetConnection.getMetaData()).thenReturn(targetDatabaseMetaData);
        when(targetDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(targetDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(targetDatabaseMetaData.getDatabaseProductVersion()).thenReturn("16");
        when(targetConnection.prepareStatement(anyString())).thenReturn(targetPreparedStatement);
        when(targetPreparedStatement.executeQuery()).thenReturn(targetResultSet);
        when(targetPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });
        when(targetResultSet.getMetaData()).thenReturn(targetResultSetMetaData);
        when(targetResultSetMetaData.getColumnCount()).thenReturn(1);
        when(targetResultSetMetaData.getColumnLabel(1)).thenReturn("created_date");

        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("value");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("created_date");

        final long result = DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table");

        assertEquals(1, result);
        verify(targetConnection).prepareStatement("INSERT INTO target_table(created_date) VALUES (?)");
        verify(targetConnection, never()).prepareStatement("INSERT INTO target_table(\"created_date\") VALUES (?)");
        verify(targetConnection, never()).prepareStatement("INSERT INTO target_table(`created_date`) VALUES (?)");
    }

    @Test
    public void testCopyBetweenPreparedStatements() throws SQLException {
        // Setup
        PreparedStatement targetPreparedStatement = mock(PreparedStatement.class);
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("value");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(targetPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> stmtSetter = (pq, rs) -> pq.setObject(1, rs.getObject(1));

        // Execute
        long result = DataTransferUtil.copy(mockPreparedStatement, targetPreparedStatement, 2, 10, stmtSetter);

        // Verify
        assertEquals(3, result);
        verify(targetPreparedStatement, times(2)).executeBatch(); // 3 rows with batch size 2
    }

    @Test
    public void testCopyWithLargeBatchInterval() throws SQLException {
        // Setup
        PreparedStatement targetPreparedStatement = mock(PreparedStatement.class);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("value");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(targetPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> stmtSetter = (pq, rs) -> pq.setObject(1, rs.getObject(1));

        long startTime = System.currentTimeMillis();

        // Execute
        long result = DataTransferUtil.copy(mockPreparedStatement, targetPreparedStatement, 1, 50, stmtSetter); // 50ms interval

        long endTime = System.currentTimeMillis();

        // Verify
        assertEquals(2, result);
        verify(targetPreparedStatement, times(2)).executeBatch();
        assertTrue((endTime - startTime) >= 50); // At least one interval delay
    }

    // copy(Connection, String, Connection, String) - delegates to full copy with default sizes (line 3007-3008)
    @Test
    public void testCopyBetweenConnectionsWithCustomSql() throws SQLException {
        Connection targetConn = mock(Connection.class);
        PreparedStatement targetStmt = mock(PreparedStatement.class);
        DatabaseMetaData targetMeta = mock(DatabaseMetaData.class);

        when(targetConn.getMetaData()).thenReturn(targetMeta);
        when(targetMeta.getDatabaseProductName()).thenReturn("MySQL");
        when(targetMeta.getIdentifierQuoteString()).thenReturn("`");
        when(targetMeta.getDatabaseProductVersion()).thenReturn("8");
        when(targetConn.prepareStatement(anyString())).thenReturn(targetStmt);
        when(mockConnection.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(mockPreparedStatement);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("row1");
        when(targetStmt.executeBatch()).thenReturn(new int[] { 1 });

        long result = DataTransferUtil.copy(mockConnection, "SELECT * FROM src", targetConn, "INSERT INTO dst VALUES (?)");

        assertEquals(1, result);
        verify(targetStmt).addBatch();
        verify(targetStmt).executeBatch();
    }

    @Test
    void automaticFetchSizeRespectsRowLimitsAndUnsupportedHints() throws SQLException {
        final String selectSql = "SELECT id FROM src";
        final String insertSql = "INSERT INTO dst(id) VALUES (?)";
        final SameConnectionFixture limited = new SameConnectionFixture("H2");
        when(limited.selectStmt.getMaxRows()).thenReturn(1);
        Mockito.doThrow(new SQLFeatureNotSupportedException()).when(limited.selectStmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        assertEquals(1, DataTransferUtil.copyFrom(limited.dataSource, selectSql).to(limited.dataSource, insertSql));
        limited.verifyReadWithFetchSize(1);

        final SameConnectionFixture unsupported = new SameConnectionFixture("H2");
        Mockito.doThrow(new SQLFeatureNotSupportedException()).when(unsupported.selectStmt).setFetchSize(anyInt());
        assertEquals(1, DataTransferUtil.copy(unsupported.conn, selectSql, unsupported.conn, insertSql));
        unsupported.verifyReadWithFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
    }

    @Test
    void copyRecognizesOptionalDirectionBySqlStateAndStillRejectsConnectionFailures() throws SQLException {
        final String selectSql = "SELECT id FROM src";
        final String insertSql = "INSERT INTO dst(id) VALUES (?)";
        final SameConnectionFixture optional = new SameConnectionFixture("H2");
        Mockito.doThrow(new SQLException("unsupported direction", "0A000")).when(optional.selectStmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        assertEquals(1, DataTransferUtil.copy(optional.conn, selectSql, optional.conn, insertSql));
        optional.verifyReadWithFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);

        final SameConnectionFixture broken = new SameConnectionFixture("H2");
        final SQLException failure = new SQLException("connection lost", "08006");
        Mockito.doThrow(failure).when(broken.selectStmt).setFetchDirection(ResultSet.FETCH_FORWARD);
        assertSame(failure, assertThrows(SQLException.class, () -> DataTransferUtil.copy(broken.conn, selectSql, broken.conn, insertSql)));
        verify(broken.selectStmt, never()).executeQuery();
    }

    @ParameterizedTest
    @ValueSource(strings = { "source", "connection", "statement" })
    void copyBuilder_usesCustomSetterAndClosesOnlyOwnedResources(final String path) throws SQLException {
        final String select = "SELECT id FROM src";
        final String insert = "INSERT INTO dst(id) VALUES (?)";
        final SameConnectionFixture fixture = new SameConnectionFixture("H2");
        final Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = (query, row) -> query.setString(1, "copy-" + row.getObject(1));

        final long copied = switch (path) {
            case "source" -> DataTransferUtil.copyFrom(fixture.dataSource, select)
                    .batchSize(1)
                    .batchInterval(Duration.ZERO)
                    .parameterSetter(setter)
                    .to(fixture.dataSource, insert);
            case "connection" -> DataTransferUtil.copyFrom(fixture.conn, select)
                    .batchSize(1)
                    .batchInterval(Duration.ZERO)
                    .parameterSetter(setter)
                    .to(fixture.conn, insert);
            case "statement" -> DataTransferUtil.copyFrom(fixture.selectStmt)
                    .batchSize(1)
                    .batchInterval(Duration.ZERO)
                    .parameterSetter(setter)
                    .to(fixture.insertStmt);
            default -> throw new AssertionError(path);
        };

        assertEquals(1L, copied);
        verify(fixture.insertStmt).setString(1, "copy-value");
        verify(fixture.insertStmt).executeBatch();
        verify(fixture.rs).close();
        final int owned = "statement".equals(path) ? 0 : 1;
        verify(fixture.selectStmt, times(owned)).close();
        verify(fixture.insertStmt, times(owned)).close();
        if (!"source".equals(path)) {
            verify(fixture.conn, never()).close();
        }
    }

    @Test
    void dataSourceCopy_defaultSetterHonorsExplicitFetchAndBatchSizes() throws SQLException {
        final SameConnectionFixture fixture = new SameConnectionFixture("H2");
        assertEquals(1L, DataTransferUtil.copy(fixture.dataSource, "SELECT id FROM src", 23, fixture.dataSource, "INSERT INTO dst VALUES (?)", 1));
        fixture.verifyReadWithFetchSize(23);
        verify(fixture.insertStmt).setString(1, "value");
    }

    @Test
    void explicitCopySizesReachTheDriverUnchangedEvenWhenEqualToTheDefault() throws SQLException {
        final String selectSql = "SELECT id FROM src";
        final String insertSql = "INSERT INTO dst(id) VALUES (?)";
        final SameConnectionFixture requested = new SameConnectionFixture("PostgreSQL");
        when(requested.selectStmt.getMaxRows()).thenReturn(1);
        assertEquals(1, DataTransferUtil.copyFrom(requested.dataSource, selectSql).fetchSize(5000).to(requested.dataSource, insertSql));
        requested.verifyReadWithFetchSize(5000);

        final SameConnectionFixture zero = new SameConnectionFixture("PostgreSQL");
        assertEquals(1, DataTransferUtil.copy(zero.conn, selectSql, 0, zero.conn, insertSql, 1));
        zero.verifyReadWithFetchSize(0);

        final SameConnectionFixture shared = new SameConnectionFixture("MySQL");
        when(shared.selectStmt.getMaxRows()).thenReturn(2);
        assertEquals(1, DataTransferUtil.copy(shared.dataSource, selectSql, JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, shared.dataSource, insertSql, 1,
                0L, (query, row) -> query.setObject(1, row.getObject(1))));
        shared.verifyReadWithFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);

        final SameConnectionFixture rejected = new SameConnectionFixture("H2");
        final SQLFeatureNotSupportedException failure = new SQLFeatureNotSupportedException();
        Mockito.doThrow(failure).when(rejected.selectStmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        assertSame(failure,
                assertThrows(SQLException.class,
                        () -> DataTransferUtil.copyFrom(rejected.conn, selectSql)
                                .fetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET)
                                .to(rejected.conn, insertSql)));
        verify(rejected.selectStmt).close();
        verify(rejected.selectStmt, never()).executeQuery();
    }

    @Test
    void automaticCopyKeepsALargerConfiguredFetchSize() throws SQLException {
        final SameConnectionFixture shared = new SameConnectionFixture("H2");
        when(shared.selectStmt.getFetchSize()).thenReturn(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET + 1);
        assertEquals(1, DataTransferUtil.copyFrom(shared.conn, "SELECT id FROM src").to(shared.conn, "INSERT INTO dst(id) VALUES (?)"));
        verify(shared.selectStmt, never()).setFetchSize(anyInt());
    }

    @Test
    void tableCopyKeepsTheProbeFailureWhenBothResourcesRepeatItOnClose() throws SQLException {
        final Connection source = mock(Connection.class);
        final Connection target = mock(Connection.class);
        final PreparedStatement probe = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final SQLException failure = new SQLException("metadata failed");
        when(source.prepareStatement(anyString())).thenReturn(probe);
        when(probe.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenThrow(failure);
        Mockito.doThrow(failure).when(rows).close();
        Mockito.doThrow(failure).when(probe).close();

        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.copyTable(source, "src").to(target, "dst")).getCause());
        verify(rows).close();
        verify(probe).close();
        verifyNoInteractions(target);
    }

    @Test
    void sharedConnectionMustDisableAnInheritedStreamingCursorBeforeCopying() throws SQLException {
        final SameConnectionFixture source = new SameConnectionFixture("MySQL");
        when(source.selectStmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        final SQLFeatureNotSupportedException failure = new SQLFeatureNotSupportedException();
        Mockito.doThrow(failure).when(source.selectStmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);

        assertSame(failure, assertThrows(SQLException.class,
                () -> DataTransferUtil.copyFrom(source.conn, "SELECT id FROM src").to(source.conn, "INSERT INTO dst(id) VALUES (?)")));
        verify(source.selectStmt).close();
        verify(source.selectStmt, never()).executeQuery();
        verifyNoInteractions(source.insertStmt);
    }

    // MySQL/MariaDB cannot run the batch inserts on a connection whose streaming result set is still open. When the
    // source and target resolve to the same connection (one connection passed twice, or one DataSource inside a Spring
    // transaction), the source must be read with the plain fetch-size hint instead of Integer.MIN_VALUE streaming.
    @Test
    public void testCopy_SameMySqlConnectionDoesNotStreamSource() throws SQLException {
        final String selectSql = "SELECT id FROM src";
        final String insertSql = "INSERT INTO dst(id) VALUES (?)";

        final SameConnectionFixture viaConnection = new SameConnectionFixture("MySQL");
        when(viaConnection.selectStmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        assertEquals(1, DataTransferUtil.copy(viaConnection.conn, selectSql, viaConnection.conn, insertSql));
        viaConnection.verifyReadWithFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);

        final SameConnectionFixture viaBuilder = new SameConnectionFixture("MariaDB");
        assertEquals(1, DataTransferUtil.copyFrom(viaBuilder.conn, selectSql).fetchSize(123).to(viaBuilder.conn, insertSql));
        viaBuilder.verifyReadWithFetchSize(123);

        final SameConnectionFixture viaDataSource = new SameConnectionFixture("MySQL");
        assertEquals(1, DataTransferUtil.copy(viaDataSource.dataSource, selectSql, viaDataSource.dataSource, insertSql));
        viaDataSource.verifyReadWithFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);

        final SameConnectionFixture viaDataSourceBuilder = new SameConnectionFixture("MySQL");
        assertEquals(1, DataTransferUtil.copyFrom(viaDataSourceBuilder.dataSource, selectSql).fetchSize(77).to(viaDataSourceBuilder.dataSource, insertSql));
        viaDataSourceBuilder.verifyReadWithFetchSize(77);
    }

    // Table copies reach the same code path: one DataSource on both sides (as inside a Spring transaction) yields one connection.
    @Test
    public void testCopyTable_SameMySqlDataSourceDoesNotStreamSource() throws SQLException {
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        when(mockConnection.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(selectStmt);
        when(selectStmt.executeQuery()).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(anyInt())).thenReturn("value");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        assertEquals(1, DataTransferUtil.copy(mockDataSource, mockDataSource, "src_table", "dst_table"));

        verify(selectStmt).setFetchSize(Math.max(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, JdbcUtil.DEFAULT_BATCH_SIZE));
        verify(selectStmt, never()).setFetchSize(Integer.MIN_VALUE);
        verify(mockPreparedStatement).executeBatch();
    }

    @Test
    void copyUsesStreamingWhenOnlyTheVersionIdentifiesMariaDb() throws SQLException {
        final SameConnectionFixture source = new SameConnectionFixture("ProxySQL");
        final SameConnectionFixture target = new SameConnectionFixture("H2");
        when(source.conn.getMetaData().getDatabaseProductVersion()).thenReturn("5.5.5-10.11.6-MariaDB");

        assertEquals(1, DataTransferUtil.copyFrom(source.conn, "SELECT id FROM src").fetchSize(123).to(target.conn, "INSERT INTO dst(id) VALUES (?)"));

        verify(source.selectStmt).setFetchSize(Integer.MIN_VALUE);
        verify(source.selectStmt, never()).setFetchSize(123);
        verify(target.insertStmt).executeBatch();
    }

    // Guard: distinct MySQL connections keep streaming the source row by row.
    @Test
    public void testCopy_DistinctMySqlConnectionsStillStreamSource() throws SQLException {
        final SameConnectionFixture source = new SameConnectionFixture("MySQL");
        final SameConnectionFixture target = new SameConnectionFixture("MySQL");

        assertEquals(1, DataTransferUtil.copyFrom(source.conn, "SELECT id FROM src").fetchSize(123).to(target.conn, "INSERT INTO dst(id) VALUES (?)"));

        verify(source.selectStmt).setFetchSize(Integer.MIN_VALUE);
        verify(source.selectStmt, never()).setFetchSize(123);
    }

    // Spring's TransactionAwareDataSourceProxy hands out a distinct ConnectionProxy around the transaction's connection on
    // every acquisition, so comparing the two Connection objects by identity saw two connections and streamed the source
    // ("Streaming result set ... is still active" on the batch insert); the underlying connections decide.
    @Test
    public void testCopy_SpringConnectionProxiesOfOneMySqlConnectionDoNotStreamSource() throws SQLException {
        final String selectSql = "SELECT id FROM src";
        final String insertSql = "INSERT INTO dst(id) VALUES (?)";

        final SameConnectionFixture viaConnection = new SameConnectionFixture("MySQL");
        assertEquals(1, DataTransferUtil.copy(springConnectionProxy(viaConnection.conn), selectSql, springConnectionProxy(viaConnection.conn), insertSql));
        viaConnection.verifyReadWithFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);

        // Proxy layers are unwrapped repeatedly.
        final SameConnectionFixture viaBuilder = new SameConnectionFixture("MariaDB");
        assertEquals(1,
                DataTransferUtil.copyFrom(springConnectionProxy(springConnectionProxy(viaBuilder.conn)), selectSql)
                        .fetchSize(123)
                        .to(springConnectionProxy(viaBuilder.conn), insertSql));
        viaBuilder.verifyReadWithFetchSize(123);

        // Proxies of distinct connections still stream.
        final SameConnectionFixture source = new SameConnectionFixture("MySQL");
        final SameConnectionFixture target = new SameConnectionFixture("MySQL");
        assertEquals(1, DataTransferUtil.copy(springConnectionProxy(source.conn), selectSql, springConnectionProxy(target.conn), insertSql));
        verify(source.selectStmt).setFetchSize(Integer.MIN_VALUE);
    }

    // The shape this guards: one TransactionAwareDataSourceProxy used for both sides of a copy inside a Spring-managed
    // transaction run without transaction synchronization, so each acquisition from the proxy yields a new handle around the
    // transaction's connection (with synchronization active, Spring binds the first handle and returns it again).
    @Test
    public void testCopy_TransactionAwareDataSourceProxyInsideSpringTransactionDoesNotStreamSource() throws SQLException {
        final SameConnectionFixture fixture = new SameConnectionFixture("MySQL");
        final DataSource proxyDataSource = new TransactionAwareDataSourceProxy(fixture.dataSource);
        TransactionSynchronizationManager.bindResource(fixture.dataSource, new ConnectionHolder(fixture.conn));

        try {
            assertEquals(1, DataTransferUtil.copy(proxyDataSource, "SELECT id FROM src", proxyDataSource, "INSERT INTO dst(id) VALUES (?)"));
        } finally {
            TransactionSynchronizationManager.unbindResource(fixture.dataSource);
        }

        fixture.verifyReadWithFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        // The transaction's connection served both sides and stays open for the transaction.
        verify(fixture.dataSource, never()).getConnection();
        verify(fixture.conn, never()).close();
    }

    @Test
    public void cyclicSpringConnectionProxiesFailBeforeStreaming() {
        final ConnectionProxy first = mock(ConnectionProxy.class);
        final ConnectionProxy second = mock(ConnectionProxy.class);
        // End the chain on a second pass so a regression fails the assertion without hanging the suite.
        final Connection fallback = mock(Connection.class);
        when(first.getTargetConnection()).thenReturn(second, fallback);
        when(second.getTargetConnection()).thenReturn(first);

        assertThrows(IllegalStateException.class, () -> DataTransferUtil.isSameConnection(first, second));
        verify(first).getTargetConnection();
        verify(second).getTargetConnection();
    }

    @Test
    void failedSpringConnectionLookupRestoresTheInterrupt() {
        final ConnectionProxy proxy = mock(ConnectionProxy.class);
        when(proxy.getTargetConnection()).thenThrow(new com.landawn.abacus.exception.UncheckedInterruptedException(new InterruptedException()));
        try {
            assertFalse(DataTransferUtil.isSameConnection(proxy, mock(Connection.class)));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void isSameConnection_missingOrSelfReferentialSpringTargetsStopAtTheProxy() {
        final ConnectionProxy missing = mock(ConnectionProxy.class);
        final ConnectionProxy self = mock(ConnectionProxy.class);
        when(self.getTargetConnection()).thenReturn(self);

        assertFalse(DataTransferUtil.isSameConnection(self, missing));
        assertTrue(DataTransferUtil.isSameConnection(springConnectionProxy(missing), missing));
        assertTrue(DataTransferUtil.isSameConnection(springConnectionProxy(self), self));
    }

    @Test
    public void testIsSameConnection_UnwrapsSpringConnectionProxiesOnly() throws SQLException {
        final Connection conn = mock(Connection.class);
        final Connection other = mock(Connection.class);

        assertTrue(DataTransferUtil.isSameConnection(conn, conn));
        assertFalse(DataTransferUtil.isSameConnection(conn, other));
        assertTrue(DataTransferUtil.isSameConnection(springConnectionProxy(conn), springConnectionProxy(conn)));
        assertTrue(DataTransferUtil.isSameConnection(conn, springConnectionProxy(springConnectionProxy(conn))));
        assertFalse(DataTransferUtil.isSameConnection(springConnectionProxy(conn), springConnectionProxy(other)));

        // A proxy whose target cannot be obtained (e.g. a closed transaction-aware handle) is left as it is; the statement
        // prepared on it reports the failure.
        final Connection closedHandle = (Connection) Proxy.newProxyInstance(ConnectionProxy.class.getClassLoader(), new Class<?>[] { ConnectionProxy.class },
                (proxy, method, args) -> {
                    if ("toString".equals(method.getName())) {
                        return "closed handle";
                    }

                    throw new IllegalStateException("Connection handle already closed");
                });
        assertFalse(DataTransferUtil.isSameConnection(closedHandle, conn));
        assertFalse(DataTransferUtil.isSameConnection(springConnectionProxy(conn), closedHandle));
    }

    // A LinkageError while a Spring proxy obtained its target connection (through its data source's driver) turned the
    // unwrapping off for the rest of the JVM's life and answered "different connections", which could let MySQL/MariaDB stream
    // the source rows on the connection the inserts then use. It propagates now, and the unwrapping stays on.
    @Test
    public void testIsSameConnection_ALinkageErrorObtainingATargetConnectionPropagates() {
        final Connection conn = mock(Connection.class);
        final UnsatisfiedLinkError driverFailure = new UnsatisfiedLinkError("no native driver library");
        final Connection failingHandle = (Connection) Proxy.newProxyInstance(ConnectionProxy.class.getClassLoader(), new Class<?>[] { ConnectionProxy.class },
                (proxy, method, args) -> {
                    if ("toString".equals(method.getName())) {
                        return "failing handle";
                    }

                    throw driverFailure;
                });

        assertSame(driverFailure, assertThrows(UnsatisfiedLinkError.class, () -> DataTransferUtil.isSameConnection(failingHandle, conn)));
        assertSame(driverFailure, assertThrows(UnsatisfiedLinkError.class, () -> DataTransferUtil.isSameConnection(conn, failingHandle)));
        assertTrue(DataTransferUtil.isSameConnection(springConnectionProxy(conn), springConnectionProxy(conn)));
    }

    /**
     * A Spring {@code ConnectionProxy} around {@code target}, as {@code TransactionAwareDataSourceProxy} creates one per acquisition.
     */
    private static Connection springConnectionProxy(final Connection target) {
        return (Connection) Proxy.newProxyInstance(ConnectionProxy.class.getClassLoader(), new Class<?>[] { ConnectionProxy.class }, (proxy, method, args) -> {
            if ("getTargetConnection".equals(method.getName())) {
                return target;
            }

            try {
                return method.invoke(target, args);
            } catch (final InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    // Statements opened by a copy are closed as by try-with-resources: a close failure after an otherwise successful
    // copy propagates, and the result set opened from a caller-supplied statement is treated the same way.
    @Test
    public void testCopy_OwnedResourceCloseFailurePropagates() throws SQLException {
        final SameConnectionFixture source = new SameConnectionFixture("PostgreSQL");
        final SameConnectionFixture target = new SameConnectionFixture("PostgreSQL");
        final SQLException insertCloseFailure = new SQLException("insert statement close failed");
        Mockito.doThrow(insertCloseFailure).when(target.insertStmt).close();

        assertSame(insertCloseFailure, assertThrows(SQLException.class,
                () -> DataTransferUtil.copy(source.conn, "SELECT id FROM src", target.conn, "INSERT INTO dst(id) VALUES (?)")));
        verify(source.selectStmt).close();

        final SameConnectionFixture statements = new SameConnectionFixture("PostgreSQL");
        final SQLException resultSetCloseFailure = new SQLException("result set close failed");
        Mockito.doThrow(resultSetCloseFailure).when(statements.rs).close();

        assertSame(resultSetCloseFailure, assertThrows(SQLException.class, () -> DataTransferUtil.copyFrom(statements.selectStmt).to(statements.insertStmt)));
        verify(statements.selectStmt, never()).close();
        verify(statements.insertStmt, never()).close();
    }

    /**
     * One mocked connection (also served by a DataSource) that prepares a distinct select and insert statement and
     * yields a one-row, one-column source result.
     */
    private static final class SameConnectionFixture {
        final DataSource dataSource = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final PreparedStatement insertStmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);

        SameConnectionFixture(final String productName) throws SQLException {
            final DatabaseMetaData metaData = mock(DatabaseMetaData.class);
            final ResultSetMetaData rsMetaData = mock(ResultSetMetaData.class);

            when(dataSource.getConnection()).thenReturn(conn);
            when(conn.getMetaData()).thenReturn(metaData);
            when(metaData.getDatabaseProductName()).thenReturn(productName);
            when(metaData.getDatabaseProductVersion()).thenReturn("8");
            when(metaData.getIdentifierQuoteString()).thenReturn("`");
            when(conn.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(selectStmt);
            when(conn.prepareStatement(anyString())).thenReturn(insertStmt);
            when(selectStmt.executeQuery()).thenReturn(rs);
            when(rs.getMetaData()).thenReturn(rsMetaData);
            when(rsMetaData.getColumnCount()).thenReturn(1);
            when(rs.next()).thenReturn(true, false);
            when(rs.getObject(1)).thenReturn("value");
            when(insertStmt.executeBatch()).thenReturn(new int[] { 1 });
        }

        void verifyReadWithFetchSize(final int fetchSize) throws SQLException {
            verify(selectStmt).setFetchSize(fetchSize);
            verify(selectStmt, never()).setFetchSize(Integer.MIN_VALUE);
            verify(insertStmt).addBatch();
            verify(insertStmt).executeBatch();
        }
    }

    @Test
    public void testCopyWithSelectedColumnsRejectsNamesRequiringQuoting() throws SQLException {
        final Connection targetConnection = mock(Connection.class);
        final Collection<String> selectColumnNames = List.of("created-date");

        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table", selectColumnNames));

        verify(mockConnection, never()).prepareStatement(anyString(), anyInt(), anyInt());
        verify(targetConnection, never()).prepareStatement(anyString());
    }

    static Stream<Arguments> unquotableCopyIdentifiers() {
        return Stream.of(
                // Identifiers starting with a digit
                Arguments.of("2024_source", "target_table", "total"), Arguments.of("source_table", "2024_target", "total"),
                Arguments.of("source_table", "target_table", "2024_total"),
                // Non-simple qualified table parts
                Arguments.of("sales.source-table", "archive.target_table", "created_date"),
                Arguments.of("sales.source_table", "archive.target-table", "created_date"),
                // Quoted dots within single identifier
                Arguments.of("\"sales.source-table\"", "target_table", "created_date"),
                Arguments.of("source_table", "\"archive.target-table\"", "created_date"),
                // Embedded quotes
                Arguments.of("source_table", "target_table", "created\"date"), Arguments.of("source_table", "\"archive\"\"target\"", "created_date"),
                // Explicit delimiters on simple identifier parts
                Arguments.of("sales.\"MixedSource\"", "archive.target_table", "column_name"),
                Arguments.of("sales.source_table", "archive.\"MixedTarget\"", "column_name"),
                Arguments.of("sales.source_table", "archive.target_table", "\"MixedColumn\""));
    }

    @ParameterizedTest(name = "source={0}, target={1}, column={2}")
    @MethodSource("unquotableCopyIdentifiers")
    void copyWithSelectedColumnsRejectsUnquotableIdentifiers(final String sourceTable, final String targetTable, final String column) throws SQLException {
        final Connection targetConnection = mock(Connection.class);
        final DatabaseMetaData targetDatabaseMetaData = mock(DatabaseMetaData.class);

        when(targetConnection.getMetaData()).thenReturn(targetDatabaseMetaData);
        when(targetDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(targetDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(targetDatabaseMetaData.getDatabaseProductVersion()).thenReturn("16");

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockConnection, targetConnection, sourceTable, targetTable, List.of(column)));

        verify(mockConnection, never()).prepareStatement(anyString(), anyInt(), anyInt());
        verify(targetConnection, never()).prepareStatement(anyString());
    }

    /**
     * Regression test for connection-leak in
     * {@code copy(DataSource, DataSource, String, String, int)} and
     * {@code copy(DataSource, String, int, DataSource, String, int, long, BiConsumer)}.
     *
     * <p>Before the fix the finally block called {@code releaseConnection(source...)}
     * followed by {@code releaseConnection(target...)} as two top-level statements;
     * if the first release threw a {@link RuntimeException}, the second release was
     * silently skipped, leaking the target connection. The fix wraps the first release
     * in a nested try/finally so the second always runs.</p>
     */
    @Test
    public void testCopyDataSources_ReleasesTargetConnectionEvenWhenSourceReleaseThrows() throws SQLException {
        // Source DataSource where the connection's close() throws (simulating a release failure).
        final DataSource srcDs = mock(DataSource.class);
        final Connection srcConn = mock(Connection.class);
        when(srcDs.getConnection()).thenReturn(srcConn);
        when(srcConn.getMetaData()).thenReturn(mockDatabaseMetaData);
        // Force releaseConnection -> closeQuietly -> conn.close() to throw a RuntimeException
        // (closeQuietly catches Exception not Error; we use a RuntimeException to ensure it
        // propagates out of the finally on the first release).
        Mockito.doThrow(new RuntimeException("simulated release failure")).when(srcConn).close();

        // Target DataSource: must still have its connection released even though source release threw.
        final DataSource targetDs = mock(DataSource.class);
        final Connection targetConn = mock(Connection.class);
        final DatabaseMetaData targetMd = mock(DatabaseMetaData.class);
        when(targetDs.getConnection()).thenReturn(targetConn);
        when(targetConn.getMetaData()).thenReturn(targetMd);
        when(targetMd.getDatabaseProductName()).thenReturn("MySQL");
        when(targetMd.getIdentifierQuoteString()).thenReturn("`");
        when(targetMd.getDatabaseProductVersion()).thenReturn("8");

        // Drive copy() into the finally block by failing the SQL generation step.
        // generateSelectSql calls getMetaData(); make the source connection's metadata throw to
        // trigger the finally cleanup deterministically (we don't care which step fails as long
        // as we reach finally).
        when(srcConn.getMetaData()).thenThrow(new SQLException("simulated generation failure"));

        // copy() must propagate a failure: either the generation SQLException or the RuntimeException
        // from the source close(). We don't care which surfaces - only that one does.
        assertThrows(Exception.class, () -> DataTransferUtil.copy(srcDs, targetDs, "src_table", "dst_table", 100));

        // The fix guarantees that the target connection's close() is invoked even though the
        // source's close() threw a RuntimeException in the finally block.
        verify(targetConn).close();
    }

    // CopyFromStatement.batchInterval rejects a negative duration immediately.
    // (DataTransferUtil L3075).
    @Test
    public void testCopyFromStatement_NegativeBatchInterval_Throws() {
        final PreparedStatement targetStmt = mock(PreparedStatement.class);

        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.copyFrom(mockPreparedStatement).batchInterval(Duration.ofMillis(-1)).to(targetStmt));
    }

    @Test
    public void testCopyFromConnection_NegativeFetchSizeIsRejected() {
        final Connection targetConnection = mock(Connection.class);

        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.copyFrom(mockConnection, "SELECT value FROM source")
                        .fetchSize(-1)
                        .to(targetConnection, "INSERT INTO target(value) VALUES (?)"));
    }

    // CopyFromStatement.batchSize(0) routes a non-positive batch size into copy(...)'s argument validation
    // (DataTransferUtil L3075). The check fires before any query runs, so mock statements suffice.
    @Test
    public void testCopyFromStatement_NonPositiveBatchSize_Throws() {
        final PreparedStatement targetStmt = mock(PreparedStatement.class);

        assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.copyFrom(mockPreparedStatement)
                        .batchSize(0)
                        .parameterSetter((pq, rs) -> pq.setObject(1, rs.getObject(1)))
                        .to(targetStmt));
    }

    // Table names that parse but cannot be rendered while identifier quoting is disabled (explicit delimiters, reserved
    // names) are rejected before either connection is acquired or the source table is probed for its columns.
    @Test
    public void testCopyTables_UnrenderableTableNamesRejectedBeforeDatabaseAccess() throws SQLException {
        final DataSource targetDs = mock(DataSource.class);
        final Connection targetConn = mock(Connection.class);

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockDataSource, targetDs, "\"Users\"", "users_backup"));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockDataSource, targetDs, "users", "order"));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockDataSource, targetDs, "users", "user", List.of("id")));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(mockDataSource, "users").to(targetDs, "sales.\"Archive\""));

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockConnection, targetConn, "users", "select"));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(mockConnection, "\"Users\"").to(targetConn, "users_backup"));

        verify(mockDataSource, never()).getConnection();
        verify(targetDs, never()).getConnection();
        verifyNoInteractions(mockConnection, targetConn);
    }

    // Malformed table/column names of a table copy are rejected before either connection is acquired, and are
    // reported under the public parameter name.
    @Test
    public void testCopyTables_MalformedNamesRejectedBeforeConnectionAcquired() throws SQLException {
        final DataSource targetDs = mock(DataSource.class);

        final IllegalArgumentException source = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.copy(mockDataSource, targetDs, "a..b", "t"));
        assertTrue(source.getMessage().contains("sourceTableName"), source.getMessage());

        final IllegalArgumentException target = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.copy(mockDataSource, targetDs, "s", "a..b"));
        assertTrue(target.getMessage().contains("targetTableName"), target.getMessage());

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockDataSource, targetDs, "s", "t", List.of("a.b")));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockDataSource, targetDs, "s", "t", List.of("  ")));

        verify(mockDataSource, never()).getConnection();
        verify(targetDs, never()).getConnection();
    }

    // The single-name overloads report a bad name under their own parameter, 'tableName', not the delegate's
    // 'sourceTableName'/'targetTableName'; null resources are still reported first.
    @Test
    public void testCopyTables_SingleTableNameOverloadsReportTableNameParameter() throws SQLException {
        final DataSource targetDs = mock(DataSource.class);
        final Connection targetConn = mock(Connection.class);

        for (final String badName : new String[] { "a..b", null, "  " }) {
            final String dataSourceMessage = assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockDataSource, targetDs, badName))
                    .getMessage();
            assertTrue(dataSourceMessage.contains("tableName") && !dataSourceMessage.contains("sourceTableName"), dataSourceMessage);

            final String connectionMessage = assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockConnection, targetConn, badName))
                    .getMessage();
            assertTrue(connectionMessage.contains("tableName") && !connectionMessage.contains("sourceTableName"), connectionMessage);
        }

        assertTrue(assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy((DataSource) null, targetDs, "a..b")).getMessage()
                .contains("sourceDataSource"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(mockConnection, (Connection) null, "a..b")).getMessage()
                .contains("targetConn"));

        verify(mockDataSource, never()).getConnection();
        verify(targetDs, never()).getConnection();
        verifyNoInteractions(mockConnection, targetConn);
    }

    // ===== Table Copy SQL Generation, Metadata Probing & Savepoints =====

    @Test
    public void testCopyAllColumnsTable_ProbesMetadataOnceAndRejectsZeroColumns() throws Exception {
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);
        final DatabaseMetaData sourceMd = mock(DatabaseMetaData.class);
        final DatabaseMetaData targetMd = mock(DatabaseMetaData.class);
        when(sourceConn.getMetaData()).thenReturn(sourceMd);
        when(targetConn.getMetaData()).thenReturn(targetMd);
        when(sourceMd.getDatabaseProductName()).thenReturn("H2");
        when(sourceMd.getIdentifierQuoteString()).thenReturn("\"");
        when(sourceMd.getDatabaseProductVersion()).thenReturn("2.2");
        when(targetMd.getDatabaseProductName()).thenReturn("H2");
        when(targetMd.getIdentifierQuoteString()).thenReturn("\"");
        when(targetMd.getDatabaseProductVersion()).thenReturn("2.2");

        final PreparedStatement probeStmt = mock(PreparedStatement.class);
        final ResultSet probeRs = mock(ResultSet.class);
        final ResultSetMetaData probeRsMd = mock(ResultSetMetaData.class);
        when(sourceConn.prepareStatement("SELECT * FROM src_tbl WHERE 1 > 2")).thenReturn(probeStmt);
        when(probeStmt.executeQuery()).thenReturn(probeRs);
        when(probeRs.getMetaData()).thenReturn(probeRsMd);
        when(probeRsMd.getColumnCount()).thenReturn(2);
        when(probeRsMd.getColumnLabel(1)).thenReturn("id");
        when(probeRsMd.getColumnLabel(2)).thenReturn("name");

        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final ResultSet selectRs = mock(ResultSet.class);
        when(sourceConn.prepareStatement("SELECT id, name FROM src_tbl", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(selectStmt);
        when(selectStmt.executeQuery()).thenReturn(selectRs);
        when(selectRs.next()).thenReturn(false);

        final PreparedStatement insertStmt = mock(PreparedStatement.class);
        when(targetConn.prepareStatement("INSERT INTO dst_tbl(id, name) VALUES (?, ?)")).thenReturn(insertStmt);

        final long copied = DataTransferUtil.copy(sourceConn, targetConn, "src_tbl", "dst_tbl");
        assertEquals(0L, copied);
        verify(sourceConn, times(1)).prepareStatement("SELECT * FROM src_tbl WHERE 1 > 2");

        when(probeRsMd.getColumnCount()).thenReturn(0);
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copy(sourceConn, targetConn, "src_tbl", "dst_tbl"));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void copy_usesEachDriversQuotesAndPreservesExactColumnNames(final boolean explicitColumns) throws SQLException {
        final Connection targetConnection = mock(Connection.class);
        final DatabaseMetaData targetMetaData = mock(DatabaseMetaData.class);
        final PreparedStatement insert = mock(PreparedStatement.class);
        when(targetConnection.getMetaData()).thenReturn(targetMetaData);
        when(targetConnection.prepareStatement(anyString())).thenReturn(insert);
        when(targetMetaData.getDatabaseProductName()).thenReturn("H2");
        when(targetMetaData.getDatabaseProductVersion()).thenReturn("8");
        when(targetMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(targetMetaData.storesUpperCaseIdentifiers()).thenReturn(true);
        // Hive folds column names to lower case and quotes with backticks. MySQL never folds column names.
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("Apache Hive");
        when(mockDatabaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("ordinary");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("MixedCase");

        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
            final List<String> columns = explicitColumns ? List.of("ordinary", "\"MixedCase\"") : List.of();
            assertEquals(0, DataTransferUtil.copyTable(mockConnection, "app.\"source-items\"").columns(columns).to(targetConnection, "app.\"archive-items\""));
            final String select = explicitColumns ? "ordinary, `MixedCase`" : "`ordinary`, `MixedCase`";
            final String values = explicitColumns ? "ordinary, \"MixedCase\"" : "\"ORDINARY\", \"MixedCase\"";
            verify(mockConnection).prepareStatement("SELECT " + select + " FROM app.`source-items`", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
            verify(targetConnection).prepareStatement("INSERT INTO app.\"archive-items\"(" + values + ") VALUES (?, ?)");
            verify(insert).close();
        }
    }

    @Test
    void copy_acceptsMixedCaseColumnsWhenMySqlStoresTableNamesInLowerCase() throws SQLException {
        when(mockDatabaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("userId");
        final PreparedStatement insert = mock(PreparedStatement.class);
        when(mockConnection.prepareStatement("INSERT INTO target_table(id, userId) VALUES (?, ?)")).thenReturn(insert);

        assertEquals(0, DataTransferUtil.copyTable(mockConnection, "source_table").to(mockConnection, "target_table"));

        verify(mockConnection).prepareStatement("SELECT id, userId FROM source_table", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        verify(insert).close();
    }

    private void assertTableCopyMetadataFailure(final Connection targetConnection, final SQLException metadataFailure, final Executable copy)
            throws SQLException {
        final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, copy);

        assertSame(metadataFailure, failure.getCause());
        verify(targetConnection, never()).prepareStatement(anyString());
        verify(targetConnection, never()).prepareStatement(anyString(), anyInt(), anyInt());
        verify(mockPreparedStatement, atLeastOnce()).close();
    }

    private Connection newMySqlTargetConnection(final DatabaseMetaData targetMetaData) throws SQLException {
        final Connection targetConnection = mock(Connection.class);
        when(targetConnection.getMetaData()).thenReturn(targetMetaData);
        when(targetMetaData.getDatabaseProductName()).thenReturn("MySQL");
        when(targetMetaData.getDatabaseProductVersion()).thenReturn("8");
        when(targetMetaData.getIdentifierQuoteString()).thenReturn("`");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("col1");
        return targetConnection;
    }

    @Test
    void targetIdentifierCaseFailureIsUncheckedForConnectionCopies() throws SQLException {
        final DatabaseMetaData targetMetaData = mock(DatabaseMetaData.class);
        final Connection targetConnection = newMySqlTargetConnection(targetMetaData);
        final SQLException metadataFailure = new SQLException("metadata unavailable");
        when(targetMetaData.storesUpperCaseIdentifiers()).thenThrow(metadataFailure);

        assertTableCopyMetadataFailure(targetConnection, metadataFailure,
                () -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table"));
        assertTableCopyMetadataFailure(targetConnection, metadataFailure, () -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table"));
        assertTableCopyMetadataFailure(targetConnection, metadataFailure,
                () -> DataTransferUtil.copyTable(mockConnection, "source_table").to(targetConnection, "target_table"));
        assertTableCopyMetadataFailure(targetConnection, metadataFailure,
                () -> DataTransferUtil.copyTable(mockConnection, "source_table").batchSize(10).to(targetConnection, "target_table"));
    }

    @Test
    void sourceIdentifierCaseFailureIsUnchecked() throws SQLException {
        final DatabaseMetaData targetMetaData = mock(DatabaseMetaData.class);
        final Connection targetConnection = newMySqlTargetConnection(targetMetaData);
        final SQLException metadataFailure = new SQLException("metadata unavailable");
        when(mockDatabaseMetaData.storesLowerCaseIdentifiers()).thenThrow(metadataFailure);

        assertTableCopyMetadataFailure(targetConnection, metadataFailure,
                () -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table"));
    }

    @Test
    void targetIdentifierCaseFailureIsUncheckedForDataSourceCopies() throws SQLException {
        final DatabaseMetaData targetMetaData = mock(DatabaseMetaData.class);
        final Connection targetConnection = newMySqlTargetConnection(targetMetaData);
        final DataSource targetDataSource = mock(DataSource.class);
        when(targetDataSource.getConnection()).thenReturn(targetConnection);
        final SQLException metadataFailure = new SQLException("metadata unavailable");
        when(targetMetaData.storesUpperCaseIdentifiers()).thenThrow(metadataFailure);

        assertTableCopyMetadataFailure(targetConnection, metadataFailure,
                () -> DataTransferUtil.copy(mockDataSource, targetDataSource, "source_table", "target_table"));
        assertTableCopyMetadataFailure(targetConnection, metadataFailure,
                () -> DataTransferUtil.copyTable(mockDataSource, "source_table").to(targetDataSource, "target_table"));
        verify(mockConnection, atLeastOnce()).close();
        verify(targetConnection, atLeastOnce()).close();
    }

    @Test
    void sourceProbeFailureIsUnchecked() throws SQLException {
        final DatabaseMetaData targetMetaData = mock(DatabaseMetaData.class);
        final Connection targetConnection = newMySqlTargetConnection(targetMetaData);
        final SQLException metadataFailure = new SQLException("metadata unavailable");
        when(mockPreparedStatement.executeQuery()).thenThrow(metadataFailure);

        assertTableCopyMetadataFailure(targetConnection, metadataFailure,
                () -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table"));
        assertTableCopyMetadataFailure(targetConnection, metadataFailure,
                () -> DataTransferUtil.copyTable(mockConnection, "source_table").to(targetConnection, "target_table"));
    }

    @Test
    void sourceTableWithoutColumnsIsRejected() throws SQLException {
        final DatabaseMetaData targetMetaData = mock(DatabaseMetaData.class);
        final Connection targetConnection = newMySqlTargetConnection(targetMetaData);
        final DataSource targetDataSource = mock(DataSource.class);
        when(targetDataSource.getConnection()).thenReturn(targetConnection);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(0);

        for (final Executable copy : new Executable[] { () -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table"),
                () -> DataTransferUtil.copy(mockConnection, targetConnection, "source_table", "target_table", 10),
                () -> DataTransferUtil.copyTable(mockConnection, "source_table").to(targetConnection, "target_table"),
                () -> DataTransferUtil.copy(mockDataSource, targetDataSource, "source_table", "target_table"),
                () -> DataTransferUtil.copyTable(mockDataSource, "source_table").to(targetDataSource, "target_table") }) {
            assertEquals("No column found in table: source_table", assertThrows(IllegalArgumentException.class, copy).getMessage());
        }

        verify(targetConnection, never()).prepareStatement(anyString());
    }

    @Test
    void tableCopyProbeDistinguishesNullResultSetAndNullMetadataFromZeroColumns() throws SQLException {
        final Connection targetConn = mock(Connection.class);

        final Connection nullRsConn = mock(Connection.class);
        final PreparedStatement nullRsStmt = mock(PreparedStatement.class);
        when(nullRsConn.prepareStatement(anyString())).thenReturn(nullRsStmt);
        when(nullRsStmt.executeQuery()).thenReturn(null);
        final UncheckedSQLException nullRsError = assertThrows(UncheckedSQLException.class, () -> DataTransferUtil.copy(nullRsConn, targetConn, "src", "dst"));
        assertInstanceOf(SQLException.class, nullRsError.getCause());

        final Connection nullMetaConn = mock(Connection.class);
        final PreparedStatement nullMetaStmt = mock(PreparedStatement.class);
        final ResultSet nullMetaRs = mock(ResultSet.class);
        when(nullMetaConn.prepareStatement(anyString())).thenReturn(nullMetaStmt);
        when(nullMetaStmt.executeQuery()).thenReturn(nullMetaRs);
        when(nullMetaRs.getMetaData()).thenReturn(null);
        final UncheckedSQLException nullMetaError = assertThrows(UncheckedSQLException.class,
                () -> DataTransferUtil.copy(nullMetaConn, targetConn, "src", "dst"));
        assertInstanceOf(SQLException.class, nullMetaError.getCause());

        final Connection zeroColConn = mock(Connection.class);
        final PreparedStatement zeroColStmt = mock(PreparedStatement.class);
        final ResultSet zeroColRs = mock(ResultSet.class);
        final ResultSetMetaData zeroColMeta = mock(ResultSetMetaData.class);
        when(zeroColConn.prepareStatement(anyString())).thenReturn(zeroColStmt);
        when(zeroColStmt.executeQuery()).thenReturn(zeroColRs);
        when(zeroColRs.getMetaData()).thenReturn(zeroColMeta);
        when(zeroColMeta.getColumnCount()).thenReturn(0);
        final IllegalArgumentException zeroColError = assertThrows(IllegalArgumentException.class,
                () -> DataTransferUtil.copy(zeroColConn, targetConn, "src", "dst"));
        assertEquals("No column found in table: src", zeroColError.getMessage());
    }

    private static String invokeSqlGenerator(final String name, final Connection conn, final String tableName, final Collection<String> columns)
            throws Throwable {
        final Method generator = DataTransferUtil.class.getDeclaredMethod(name, Connection.class, String.class, Collection.class);
        generator.setAccessible(true);

        try {
            return (String) generator.invoke(null, conn, tableName, columns);
        } catch (final InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    void sqlGeneratorsWithColumnsRejectANullTableNameWithIllegalArgumentException() {
        for (final String generator : List.of("generateSelectSql", "generateInsertSql")) {
            assertThrows(IllegalArgumentException.class, () -> invokeSqlGenerator(generator, mockConnection, null, List.of("col1")), generator);
            assertThrows(IllegalArgumentException.class, () -> invokeSqlGenerator(generator, mockConnection, " ", List.of("col1")), generator);
        }
    }

    @Test
    void sqlGeneratorsWithColumnsRenderTheTableName() throws Throwable {
        assertEquals("SELECT col1, col2 FROM db.source_table",
                invokeSqlGenerator("generateSelectSql", mockConnection, "db.source_table", List.of("col1", "col2")));
        assertEquals("INSERT INTO db.target_table(col1, col2) VALUES (?, ?)",
                invokeSqlGenerator("generateInsertSql", mockConnection, "db.target_table", List.of("col1", "col2")));
    }

    @Test
    void sqlGenerators_rejectEmptyColumnsAndRenderMultiColumnSqlCleanly() throws Throwable {
        assertEquals("SELECT id, name, amount FROM src_tbl",
                invokeSqlGenerator("generateSelectSql", mockConnection, "src_tbl", List.of("id", "name", "amount")));
        assertEquals("INSERT INTO dst_tbl(id, name, amount) VALUES (?, ?, ?)",
                invokeSqlGenerator("generateInsertSql", mockConnection, "dst_tbl", List.of("id", "name", "amount")));

        assertThrows(IllegalArgumentException.class, () -> invokeSqlGenerator("generateSelectSql", mockConnection, "src_tbl", List.of()));
        assertThrows(IllegalArgumentException.class, () -> invokeSqlGenerator("generateInsertSql", mockConnection, "dst_tbl", List.of()));
    }

    @Test
    void copyTable_postgreSqlProbeFailureRollsBackToSavepointAndReleasesIt() throws Exception {
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);
        final DatabaseMetaData sourceMd = mock(DatabaseMetaData.class);
        final Savepoint savepoint = mock(Savepoint.class);
        final PreparedStatement probeStmt = mock(PreparedStatement.class);
        final SQLException missingTable = new SQLException("relation \"missing_tbl\" does not exist", "42P01");

        when(sourceConn.getMetaData()).thenReturn(sourceMd);
        when(sourceMd.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(sourceConn.getAutoCommit()).thenReturn(false);
        when(sourceConn.setSavepoint()).thenReturn(savepoint);
        when(sourceConn.prepareStatement("SELECT * FROM missing_tbl WHERE 1 > 2")).thenReturn(probeStmt);
        when(probeStmt.executeQuery()).thenThrow(missingTable);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                () -> DataTransferUtil.copyTable(sourceConn, "missing_tbl").to(targetConn, "dst_tbl"));

        assertSame(missingTable, thrown.getCause());
        verify(sourceConn).setSavepoint();
        verify(sourceConn).rollback(savepoint);
        verify(sourceConn).releaseSavepoint(savepoint);
        verify(probeStmt).close();
        verifyNoInteractions(targetConn);
    }

    @Test
    void copyTable_postgreSqlProbeSuccessReleasesSavepointWithoutRollback() throws Exception {
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);
        final DatabaseMetaData sourceMd = mock(DatabaseMetaData.class);
        final DatabaseMetaData targetMd = mock(DatabaseMetaData.class);
        final Savepoint savepoint = mock(Savepoint.class);
        final PreparedStatement probeStmt = mock(PreparedStatement.class);
        final ResultSet probeRs = mock(ResultSet.class);
        final ResultSetMetaData probeRsMd = mock(ResultSetMetaData.class);
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final ResultSet selectRs = mock(ResultSet.class);
        final PreparedStatement insertStmt = mock(PreparedStatement.class);

        when(sourceConn.getMetaData()).thenReturn(sourceMd);
        when(sourceMd.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(sourceMd.getDatabaseProductVersion()).thenReturn("16");
        when(sourceMd.storesLowerCaseIdentifiers()).thenReturn(true);
        when(sourceConn.getAutoCommit()).thenReturn(false);
        when(sourceConn.setSavepoint()).thenReturn(savepoint);
        when(sourceConn.prepareStatement("SELECT * FROM src_tbl WHERE 1 > 2")).thenReturn(probeStmt);
        when(probeStmt.executeQuery()).thenReturn(probeRs);
        when(probeRs.getMetaData()).thenReturn(probeRsMd);
        when(probeRsMd.getColumnCount()).thenReturn(1);
        when(probeRsMd.getColumnLabel(1)).thenReturn("id");
        when(sourceConn.prepareStatement("SELECT id FROM src_tbl", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(selectStmt);
        when(selectStmt.executeQuery()).thenReturn(selectRs);
        when(selectRs.next()).thenReturn(false);

        when(targetConn.getMetaData()).thenReturn(targetMd);
        when(targetMd.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(targetMd.getDatabaseProductVersion()).thenReturn("16");
        when(targetMd.storesLowerCaseIdentifiers()).thenReturn(true);
        when(targetConn.prepareStatement("INSERT INTO dst_tbl(id) VALUES (?)")).thenReturn(insertStmt);

        assertEquals(0L, DataTransferUtil.copyTable(sourceConn, "src_tbl").to(targetConn, "dst_tbl"));

        verify(sourceConn).setSavepoint();
        verify(sourceConn, never()).rollback(any(Savepoint.class));
        verify(sourceConn).releaseSavepoint(savepoint);
    }

    @Test
    void copyTable_nonPostgreSqlDoesNotSetSavepointForProbe() throws Exception {
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);
        final DatabaseMetaData sourceMd = mock(DatabaseMetaData.class);
        final DatabaseMetaData targetMd = mock(DatabaseMetaData.class);
        final PreparedStatement probeStmt = mock(PreparedStatement.class);
        final ResultSet probeRs = mock(ResultSet.class);
        final ResultSetMetaData probeRsMd = mock(ResultSetMetaData.class);
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final ResultSet selectRs = mock(ResultSet.class);
        final PreparedStatement insertStmt = mock(PreparedStatement.class);

        when(sourceConn.getMetaData()).thenReturn(sourceMd);
        when(sourceMd.getDatabaseProductName()).thenReturn("H2");
        when(sourceMd.getDatabaseProductVersion()).thenReturn("2.2");
        when(sourceConn.getAutoCommit()).thenReturn(false);
        when(sourceConn.prepareStatement("SELECT * FROM src_tbl WHERE 1 > 2")).thenReturn(probeStmt);
        when(probeStmt.executeQuery()).thenReturn(probeRs);
        when(probeRs.getMetaData()).thenReturn(probeRsMd);
        when(probeRsMd.getColumnCount()).thenReturn(1);
        when(probeRsMd.getColumnLabel(1)).thenReturn("id");
        when(sourceConn.prepareStatement("SELECT id FROM src_tbl", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(selectStmt);
        when(selectStmt.executeQuery()).thenReturn(selectRs);
        when(selectRs.next()).thenReturn(false);

        when(targetConn.getMetaData()).thenReturn(targetMd);
        when(targetMd.getDatabaseProductName()).thenReturn("H2");
        when(targetMd.getDatabaseProductVersion()).thenReturn("2.2");
        when(targetConn.prepareStatement("INSERT INTO dst_tbl(id) VALUES (?)")).thenReturn(insertStmt);

        assertEquals(0L, DataTransferUtil.copyTable(sourceConn, "src_tbl").to(targetConn, "dst_tbl"));
        verify(sourceConn, never()).setSavepoint();
    }

    // ===== Copy Table Builders =====

    @Test
    void copyTableBuilders_explicitFetchSizeAndBatchIntervalThreadedThrough() throws Exception {
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);
        final DatabaseMetaData pgMd = mock(DatabaseMetaData.class);
        final PreparedStatement selectStmt = mock(PreparedStatement.class);
        final PreparedStatement insertStmt = mock(PreparedStatement.class);
        final ResultSet selectRs = mock(ResultSet.class);
        final ResultSetMetaData selectRsMd = mock(ResultSetMetaData.class);

        when(sourceDs.getConnection()).thenReturn(sourceConn);
        when(targetDs.getConnection()).thenReturn(targetConn);
        when(sourceConn.getMetaData()).thenReturn(pgMd);
        when(targetConn.getMetaData()).thenReturn(pgMd);
        when(pgMd.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(pgMd.getDatabaseProductVersion()).thenReturn("16");
        when(pgMd.storesLowerCaseIdentifiers()).thenReturn(true);
        when(sourceConn.prepareStatement("SELECT id FROM src_tbl", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(selectStmt);
        when(targetConn.prepareStatement("INSERT INTO dst_tbl(id) VALUES (?)")).thenReturn(insertStmt);
        when(selectStmt.executeQuery()).thenReturn(selectRs);
        when(selectRs.getMetaData()).thenReturn(selectRsMd);
        when(selectRsMd.getColumnCount()).thenReturn(1);
        when(selectRs.next()).thenReturn(true, true, false);
        when(selectRs.getObject(1)).thenReturn(1, 2);
        when(insertStmt.executeBatch()).thenReturn(new int[] { 1 });

        final long startNanos = System.nanoTime();
        final long copiedDs = DataTransferUtil.copyTable(sourceDs, "src_tbl")
                .columns(List.of("id"))
                .fetchSize(321)
                .batchSize(1)
                .batchInterval(Duration.ofMillis(25))
                .to(targetDs, "dst_tbl");
        final long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

        assertEquals(2L, copiedDs);
        assertTrue(elapsedMillis >= 20L, "expected inter-batch delay, elapsed=" + elapsedMillis + "ms");
        verify(selectStmt).setFetchSize(321);
        verify(insertStmt, times(2)).executeBatch();

        // Explicit fetchSize(0) on CopyTableFromConnection passes 0 unchanged.
        when(selectRs.next()).thenReturn(true, false);
        when(selectRs.getObject(1)).thenReturn(9);
        final long copiedConn = DataTransferUtil.copyTable(sourceConn, "src_tbl")
                .columns(List.of("id"))
                .fetchSize(0)
                .batchSize(10)
                .batchInterval(Duration.ZERO)
                .to(targetConn, "dst_tbl");

        assertEquals(1L, copiedConn);
        verify(selectStmt).setFetchSize(0);
    }

    @Test
    void copyTableBuilders_rejectInvalidFetchSizeAndBatchIntervalBeforeDatabaseAccess() {
        final DataSource sourceDs = mock(DataSource.class);
        final DataSource targetDs = mock(DataSource.class);
        final Connection sourceConn = mock(Connection.class);
        final Connection targetConn = mock(Connection.class);

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceDs, "src").fetchSize(-1).to(targetDs, "dst"));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceConn, "src").fetchSize(-1).to(targetConn, "dst"));

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceDs, "src").batchInterval(null));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceDs, "src").batchInterval(Duration.ofMillis(-1)));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceDs, "src").batchInterval(Duration.ofSeconds(Long.MAX_VALUE)));

        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceConn, "src").batchInterval(null));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceConn, "src").batchInterval(Duration.ofMillis(-1)));
        assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.copyTable(sourceConn, "src").batchInterval(Duration.ofSeconds(Long.MAX_VALUE)));

        verifyNoInteractions(sourceDs, targetDs, sourceConn, targetConn);
    }

    @Test
    void copyTableBuilderColumnsDeclaresIllegalArgumentException() throws NoSuchMethodException {
        final Method dsColumns = DataTransferUtil.CopyTableFromDataSource.class.getMethod("columns", Collection.class);
        final Method connColumns = DataTransferUtil.CopyTableFromConnection.class.getMethod("columns", Collection.class);

        assertTrue(Arrays.asList(dsColumns.getExceptionTypes()).contains(IllegalArgumentException.class));
        assertTrue(Arrays.asList(connColumns.getExceptionTypes()).contains(IllegalArgumentException.class));
    }

    // ===== Default Copy Parameter Setter & Missing Metadata =====

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void missingMetadataCannotQueuePreviouslyBoundValues(final boolean useColumnGetter) throws SQLException {
        final PreparedStatement target = mock(PreparedStatement.class);
        target.setInt(1, 999);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getMetaData()).thenReturn(null);
        final var copy = DataTransferUtil.copyFrom(mockPreparedStatement);
        if (useColumnGetter) {
            copy.parameterSetter(DataTransferUtil.newResultSetParameterSetter(ResultSet::getInt));
        }

        // Treating missing metadata as zero columns would submit the old parameter once for each source row.
        assertThrows(SQLException.class, () -> copy.to(target));

        verify(target, never()).addBatch();
        verify(target, never()).executeBatch();
        verify(target, never()).clearBatch();
        verify(target, never()).close();
        verify(mockPreparedStatement, never()).close();
        verify(mockResultSet).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "Oracle", "MySQL", "PostgreSQL" })
    void defaultCopySetterBindsADateOfATimestampColumnAsTimestampOnEveryDatabase(final String productName) throws Exception {
        final Date date = Date.valueOf("2024-05-06");
        final Timestamp timestamp = Timestamp.valueOf("2024-05-06 07:08:09");
        final List<Object> bound = new ArrayList<>();
        final PreparedStatement insertStmt = insertStatementRecordingBoundValuesTo(bound);
        twoRowDateSource(productName, "java.sql.Timestamp", date, timestamp);

        assertEquals(2L, DataTransferUtil.copyFrom(mockPreparedStatement).to(insertStmt));

        assertEquals(List.of(timestamp, timestamp), bound);
        verify(insertStmt, times(2)).addBatch();
    }

    @ParameterizedTest
    @ValueSource(strings = { "Oracle", "MySQL" })
    @SuppressWarnings("deprecation")
    void positionalCopyBindsADateOfATimestampColumnAsTimestampOnEveryDatabase(final String productName) throws Exception {
        final Date date = Date.valueOf("2024-05-06");
        final Timestamp timestamp = Timestamp.valueOf("2024-05-06 07:08:09");
        final List<Object> bound = new ArrayList<>();
        final PreparedStatement insertStmt = insertStatementRecordingBoundValuesTo(bound);
        final Connection targetConn = mock(Connection.class);
        when(targetConn.prepareStatement("INSERT INTO t (d) VALUES (?)")).thenReturn(insertStmt);
        twoRowDateSource(productName, "java.sql.Timestamp", date, timestamp);

        assertEquals(2L, DataTransferUtil.copy(mockConnection, "SELECT d FROM s", 0, targetConn, "INSERT INTO t (d) VALUES (?)", 10));

        assertEquals(List.of(timestamp, timestamp), bound);
    }

    @ParameterizedTest
    @ValueSource(strings = { "Oracle", "MySQL", "PostgreSQL" })
    void defaultCopySetterBindsADateOfADateColumnAsDateOnEveryDatabase(final String productName) throws Exception {
        final Date date = Date.valueOf("2024-05-06");
        final Timestamp timestamp = Timestamp.valueOf("2024-05-06 07:08:09");
        final List<Object> bound = new ArrayList<>();
        final PreparedStatement insertStmt = insertStatementRecordingBoundValuesTo(bound);
        twoRowDateSource(productName, "java.sql.Date", date, timestamp);

        assertEquals(2L, DataTransferUtil.copyFrom(mockPreparedStatement).to(insertStmt));

        assertEquals(List.of(date, date), bound);
        verify(mockResultSet, never()).getTimestamp(1);
    }

    /** A one-column source of the given handles; {@code events} records the target's batch calls and each handle's {@code free()}. */
    private PreparedStatement handleCopy(final List<String> events, final Object... handles) throws SQLException {
        for (int i = 0; i < handles.length; i++) {
            final String event = "free" + i;
            final Answer<Void> free = invocation -> {
                events.add(event);
                return null;
            };
            if (handles[i] instanceof final Array array) {
                doAnswer(free).when(array).free();
            } else {
                doAnswer(free).when((SQLXML) handles[i]).free();
            }
        }

        final int[] row = { -1 };
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSet.next()).thenAnswer(invocation -> ++row[0] < handles.length);
        when(mockResultSet.getObject(1)).thenAnswer(invocation -> handles[row[0]]);

        final PreparedStatement target = mock(PreparedStatement.class);
        when(target.executeBatch()).thenAnswer(invocation -> {
            events.add("execute");
            return new int[0];
        });
        return target;
    }

    @Test
    void defaultCopyFreesEachHandleOnceAfterItsBatchHasExecuted() throws SQLException {
        final Array first = mock(Array.class);
        final SQLXML second = mock(SQLXML.class);
        final Array third = mock(Array.class);
        final List<String> events = new ArrayList<>();
        final PreparedStatement target = handleCopy(events, first, second, third);

        assertEquals(3, DataTransferUtil.copyFrom(mockPreparedStatement).batchSize(2).to(target));

        // A driver may read a bound handle as late as executeBatch(). Freeing per batch bounds what is held.
        assertEquals(List.of("execute", "free0", "free1", "execute", "free2"), events);
        verify(target).setArray(1, first);
        verify(target).setSQLXML(1, second);
        verify(target).setArray(1, third);
    }

    @Test
    void failedDefaultCopyFreesTheHandlesOfQueuedAndUnqueuedRows() throws SQLException {
        final Array queued = mock(Array.class);
        final Array rejected = mock(Array.class);
        final List<String> events = new ArrayList<>();
        final PreparedStatement target = handleCopy(events, queued, rejected);
        final SQLException bindFailure = new SQLException("cannot bind");
        final SQLException freeFailure = new SQLException("cannot free");
        Mockito.doThrow(bindFailure).when(target).setArray(1, rejected);
        Mockito.doThrow(freeFailure).when(queued).free();

        assertSame(bindFailure, assertThrows(SQLException.class, () -> DataTransferUtil.copyFrom(mockPreparedStatement).to(target)));

        assertEquals(List.of(freeFailure), Arrays.asList(bindFailure.getSuppressed()));
        assertEquals(List.of("free1"), events);
        verify(queued).free();
        verify(target).clearBatch();
    }

    @Test
    void failedBatchExecutionFreesItsHandlesOnce() throws SQLException {
        final Array array = mock(Array.class);
        final List<String> events = new ArrayList<>();
        final PreparedStatement target = handleCopy(events, array);
        final SQLException executionFailure = new SQLException("batch failed");
        Mockito.doThrow(executionFailure).when(target).executeBatch();

        assertSame(executionFailure, assertThrows(SQLException.class, () -> DataTransferUtil.copyFrom(mockPreparedStatement).to(target)));

        assertEquals(List.of("free0"), events);
    }

    @Test
    void defaultCopyIgnoresAnUnsupportedFree() throws SQLException {
        final Array unsupported = mock(Array.class);
        final Array last = mock(Array.class);
        final List<String> events = new ArrayList<>();
        final PreparedStatement target = handleCopy(events, unsupported, last);
        Mockito.doThrow(new SQLFeatureNotSupportedException("free")).when(unsupported).free();

        assertEquals(2, DataTransferUtil.copyFrom(mockPreparedStatement).to(target));

        assertEquals(List.of("execute", "free1"), events);
    }

    @Test
    void failureFreeingACopiedHandleIsReportedAfterFreeingTheRest() throws SQLException {
        final Array failing = mock(Array.class);
        final Array last = mock(Array.class);
        final List<String> events = new ArrayList<>();
        final PreparedStatement target = handleCopy(events, failing, last);
        final SQLException freeFailure = new SQLException("cannot free");
        Mockito.doThrow(freeFailure).when(failing).free();

        assertSame(freeFailure, assertThrows(SQLException.class, () -> DataTransferUtil.copyFrom(mockPreparedStatement).to(target)));

        assertEquals(List.of("execute", "free1"), events);
        verify(failing).free();
        verify(target).clearBatch(); // only the cleanup of the successful execution: nothing was pending any more
    }

    @Test
    void copyLeavesHandlesBoundByACustomSetterToItsAuthor() throws SQLException {
        final Array array = mock(Array.class);
        final List<String> events = new ArrayList<>();
        final PreparedStatement target = handleCopy(events, array);

        assertEquals(1,
                DataTransferUtil.copyFrom(mockPreparedStatement)
                        .parameterSetter(DataTransferUtil.newResultSetParameterSetter(ResultSet::getObject))
                        .to(target));

        assertEquals(List.of("execute"), events);
    }

    private PreparedStatement insertStatementRecordingBoundValuesTo(final List<Object> bound) throws SQLException {
        final PreparedStatement insertStmt = mock(PreparedStatement.class);
        final Answer<Void> record = invocation -> {
            bound.add(invocation.getArgument(1));
            return null;
        };

        doAnswer(record).when(insertStmt).setObject(anyInt(), any());
        doAnswer(record).when(insertStmt).setObject(anyInt(), any(), anyInt());
        doAnswer(record).when(insertStmt).setTimestamp(anyInt(), any());
        doAnswer(record).when(insertStmt).setDate(anyInt(), any());
        when(insertStmt.executeBatch()).thenReturn(new int[] { 1, 1 });
        when(insertStmt.getConnection()).thenReturn(mockConnection);
        return insertStmt;
    }

    private void twoRowDateSource(final String productName, final String metadataClassName, final Date date, final Timestamp timestamp) throws SQLException {
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn(productName);
        when(mockDatabaseMetaData.getIdentifierQuoteString()).thenReturn("\"");
        when(mockResultSet.getStatement()).thenReturn(mockPreparedStatement);
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("d");
        when(mockResultSetMetaData.getColumnClassName(1)).thenReturn(metadataClassName);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(date);
        when(mockResultSet.getDate(1)).thenReturn(date);
        when(mockResultSet.getTimestamp(1)).thenReturn(timestamp);
    }

    // ===== Spring Connection Proxy Undeclared Checked Exceptions =====

    @Test
    void isSameConnection_springProxySneakyThrowingSQLExceptionFallsBackToProxyHandle() {
        final SQLException failure = new SQLException("proxy closed");
        final Connection proxy = new ThrowingConnectionProxy(failure);

        // Confirm the checked exception escapes getTargetConnection() directly without UndeclaredThrowableException wrapping.
        assertSame(failure, assertThrows(SQLException.class, () -> ((ConnectionProxy) proxy).getTargetConnection()));

        assertFalse(DataTransferUtil.isSameConnection(proxy, mockConnection));
        assertFalse(DataTransferUtil.isSameConnection(mockConnection, proxy));
        assertTrue(DataTransferUtil.isSameConnection(proxy, proxy));
    }

    @Test
    void isSameConnection_springProxySneakyThrowingInterruptedExceptionRestoresInterruptStatus() {
        final InterruptedException failure = new InterruptedException("unwrap interrupted");
        final Connection proxy = new ThrowingConnectionProxy(failure);

        // Confirm the checked exception escapes getTargetConnection() directly without UndeclaredThrowableException wrapping.
        assertSame(failure, assertThrows(InterruptedException.class, () -> ((ConnectionProxy) proxy).getTargetConnection()));

        try {
            assertFalse(DataTransferUtil.isSameConnection(proxy, mockConnection));
            assertTrue(Thread.currentThread().isInterrupted(), "interrupt flag must be restored when InterruptedException is caught");
        } finally {
            Thread.interrupted();
        }
    }

    @SuppressWarnings("unchecked")
    private static <X extends Throwable> void sneakyThrow(final Throwable failure) throws X {
        throw (X) failure;
    }

    // Direct ConnectionProxy implementation (not java.lang.reflect.Proxy, which wraps undeclared checked exceptions
    // in UndeclaredThrowableException) so sneaky-thrown checked exceptions exercise catch (Exception e) directly.
    private static final class ThrowingConnectionProxy implements ConnectionProxy {
        private final Throwable failure;

        ThrowingConnectionProxy(final Throwable failure) {
            this.failure = failure;
        }

        @Override
        public Connection getTargetConnection() {
            sneakyThrow(failure);
            return null;
        }

        @Override
        public String toString() {
            return "failing-spring-proxy";
        }

        @Override
        public Statement createStatement() throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql) throws SQLException {
            return null;
        }

        @Override
        public CallableStatement prepareCall(final String sql) throws SQLException {
            return null;
        }

        @Override
        public String nativeSQL(final String sql) throws SQLException {
            return null;
        }

        @Override
        public void setAutoCommit(final boolean autoCommit) throws SQLException {
        }

        @Override
        public boolean getAutoCommit() throws SQLException {
            return false;
        }

        @Override
        public void commit() throws SQLException {
        }

        @Override
        public void rollback() throws SQLException {
        }

        @Override
        public void close() throws SQLException {
        }

        @Override
        public boolean isClosed() throws SQLException {
            return false;
        }

        @Override
        public DatabaseMetaData getMetaData() throws SQLException {
            return null;
        }

        @Override
        public void setReadOnly(final boolean readOnly) throws SQLException {
        }

        @Override
        public boolean isReadOnly() throws SQLException {
            return false;
        }

        @Override
        public void setCatalog(final String catalog) throws SQLException {
        }

        @Override
        public String getCatalog() throws SQLException {
            return null;
        }

        @Override
        public void setTransactionIsolation(final int level) throws SQLException {
        }

        @Override
        public int getTransactionIsolation() throws SQLException {
            return TRANSACTION_NONE;
        }

        @Override
        public SQLWarning getWarnings() throws SQLException {
            return null;
        }

        @Override
        public void clearWarnings() throws SQLException {
        }

        @Override
        public Statement createStatement(final int resultSetType, final int resultSetConcurrency) throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int resultSetType, final int resultSetConcurrency) throws SQLException {
            return null;
        }

        @Override
        public CallableStatement prepareCall(final String sql, final int resultSetType, final int resultSetConcurrency) throws SQLException {
            return null;
        }

        @Override
        public Map<String, Class<?>> getTypeMap() throws SQLException {
            return null;
        }

        @Override
        public void setTypeMap(final Map<String, Class<?>> map) throws SQLException {
        }

        @Override
        public void setHoldability(final int holdability) throws SQLException {
        }

        @Override
        public int getHoldability() throws SQLException {
            return 0;
        }

        @Override
        public Savepoint setSavepoint() throws SQLException {
            return null;
        }

        @Override
        public Savepoint setSavepoint(final String name) throws SQLException {
            return null;
        }

        @Override
        public void rollback(final Savepoint savepoint) throws SQLException {
        }

        @Override
        public void releaseSavepoint(final Savepoint savepoint) throws SQLException {
        }

        @Override
        public Statement createStatement(final int resultSetType, final int resultSetConcurrency, final int resultSetHoldability) throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int resultSetType, final int resultSetConcurrency, final int resultSetHoldability)
                throws SQLException {
            return null;
        }

        @Override
        public CallableStatement prepareCall(final String sql, final int resultSetType, final int resultSetConcurrency, final int resultSetHoldability)
                throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int autoGeneratedKeys) throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final int[] columnIndexes) throws SQLException {
            return null;
        }

        @Override
        public PreparedStatement prepareStatement(final String sql, final String[] columnNames) throws SQLException {
            return null;
        }

        @Override
        public Clob createClob() throws SQLException {
            return null;
        }

        @Override
        public Blob createBlob() throws SQLException {
            return null;
        }

        @Override
        public NClob createNClob() throws SQLException {
            return null;
        }

        @Override
        public SQLXML createSQLXML() throws SQLException {
            return null;
        }

        @Override
        public boolean isValid(final int timeout) throws SQLException {
            return false;
        }

        @Override
        public void setClientInfo(final String name, final String value) throws SQLClientInfoException {
        }

        @Override
        public void setClientInfo(final Properties properties) throws SQLClientInfoException {
        }

        @Override
        public String getClientInfo(final String name) throws SQLException {
            return null;
        }

        @Override
        public Properties getClientInfo() throws SQLException {
            return null;
        }

        @Override
        public Array createArrayOf(final String typeName, final Object[] elements) throws SQLException {
            return null;
        }

        @Override
        public Struct createStruct(final String typeName, final Object[] attributes) throws SQLException {
            return null;
        }

        @Override
        public void setSchema(final String schema) throws SQLException {
        }

        @Override
        public String getSchema() throws SQLException {
            return null;
        }

        @Override
        public void abort(final Executor executor) throws SQLException {
        }

        @Override
        public void setNetworkTimeout(final Executor executor, final int milliseconds) throws SQLException {
        }

        @Override
        public int getNetworkTimeout() throws SQLException {
            return 0;
        }

        @Override
        public <T> T unwrap(final Class<T> iface) throws SQLException {
            return null;
        }

        @Override
        public boolean isWrapperFor(final Class<?> iface) throws SQLException {
            return false;
        }
    }
}
