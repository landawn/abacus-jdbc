package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.Throwables;

class JdbcUtilStatementPreparationTest extends JdbcUtilTestSupport {

    private static final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> NO_CREATOR = null;
    private static final String DOCS_SQL = "SELECT payload FROM docs";

    // ---- Generated Key Columns & Statement Creation ----

    @ParameterizedTest
    @ValueSource(strings = { "plainNames", "plainIndexes", "namedNames", "namedIndexes", "parsedNames", "parsedIndexes" })
    void generatedKeyColumnsAreCapturedBeforeConnectionAcquisition(final String variant) throws SQLException {
        final String sql = "INSERT INTO sample VALUES (?)";
        final String named = "INSERT INTO sample VALUES (:value)";
        final String[] names = { "id" };
        final int[] indexes = { 1 };
        when(mockDataSource.getConnection()).thenAnswer(call -> {
            names[0] = "version";
            indexes[0] = 2;
            return mockConnection;
        });
        when(mockConnection.prepareStatement(eq(sql), any(String[].class))).thenReturn(mockPreparedStatement);
        when(mockConnection.prepareStatement(eq(sql), any(int[].class))).thenReturn(mockPreparedStatement);

        try (var query = switch (variant) {
            case "plainNames" -> JdbcUtil.prepareQuery(mockDataSource, sql, names);
            case "plainIndexes" -> JdbcUtil.prepareQuery(mockDataSource, sql, indexes);
            case "namedNames" -> JdbcUtil.prepareNamedQuery(mockDataSource, named, names);
            case "namedIndexes" -> JdbcUtil.prepareNamedQuery(mockDataSource, named, indexes);
            case "parsedNames" -> JdbcUtil.prepareNamedQuery(mockDataSource, ParsedSql.parse(named), names);
            default -> JdbcUtil.prepareNamedQuery(mockDataSource, ParsedSql.parse(named), indexes);
        }) {
            if (variant.endsWith("Names")) {
                verify(mockConnection).prepareStatement(sql, new String[] { "id" });
            } else {
                verify(mockConnection).prepareStatement(sql, new int[] { 1 });
            }
        }
        verify(mockPreparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void driversCannotModifyReusableGeneratedKeyColumns(final boolean parsed) throws SQLException {
        final String sql = "INSERT INTO sample VALUES (?)";
        final ParsedSql named = ParsedSql.parse("INSERT INTO sample VALUES (:value)");
        final String[] names = { "id" };
        final int[] indexes = { 1 };

        when(mockConnection.prepareStatement(sql, names)).thenAnswer(call -> {
            call.getArgument(1, String[].class)[0] = "ID";
            return mockPreparedStatement;
        });
        when(mockConnection.prepareStatement(sql, indexes)).thenAnswer(call -> {
            call.getArgument(1, int[].class)[0] = 0;
            return mockPreparedStatement;
        });

        if (parsed) {
            JdbcUtil.prepareStatement(mockConnection, named, names);
            JdbcUtil.prepareStatement(mockConnection, named, indexes);
        } else {
            JdbcUtil.prepareStatement(mockConnection, sql, names);
            JdbcUtil.prepareStatement(mockConnection, sql, indexes);
        }
        assertArrayEquals(new String[] { "id" }, names);
        assertArrayEquals(new int[] { 1 }, indexes);
    }

    // ---- Named Query Preparation & Argument Validation Order ----

    @ParameterizedTest
    @ValueSource(strings = { "dsIndexes", "dsNames", "dsCreator", "connIndexes", "connNames", "connCreator" })
    void missingNamedSqlIsReportedBeforeTheStatementOption(final String variant) throws SQLException {
        final Executable call = switch (variant) {
            case "dsIndexes" -> () -> JdbcUtil.prepareNamedQuery(mockDataSource, (String) null, new int[0]);
            case "dsNames" -> () -> JdbcUtil.prepareNamedQuery(mockDataSource, (String) null, new String[0]);
            case "dsCreator" -> () -> JdbcUtil.prepareNamedQuery(mockDataSource, (String) null, NO_CREATOR);
            case "connIndexes" -> () -> JdbcUtil.prepareNamedQuery(mockConnection, (String) null, new int[0]);
            case "connNames" -> () -> JdbcUtil.prepareNamedQuery(mockConnection, (String) null, new String[0]);
            default -> () -> JdbcUtil.prepareNamedQuery(mockConnection, (String) null, NO_CREATOR);
        };

        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);

        assertTrue(e.getMessage().contains("'namedSql'"), e.getMessage());
        verify(mockDataSource, never()).getConnection();
    }

    @Test
    void namedQuery_withGeneratedKeyIndexes_bindsRepeatedMarkersAndKeepsConnectionOpen() throws SQLException {
        final String named = "INSERT INTO sample(a, b) VALUES (:v, :v)";
        final String sql = "INSERT INTO sample(a, b) VALUES (?, ?)";
        final int[] indexes = { 1, 3 };
        when(mockConnection.prepareStatement(sql, indexes)).thenReturn(mockPreparedStatement);

        try (NamedQuery query = JdbcUtil.prepareNamedQuery(mockConnection, named, indexes)) {
            query.setString("v", "text");
        }

        verify(mockConnection).prepareStatement(sql, indexes);
        verify(mockPreparedStatement).setString(1, "text");
        verify(mockPreparedStatement).setString(2, "text");
        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void namedQuery_customCreator_seesParsedSqlAndReturnsTheStatementToBind() throws SQLException {
        try (NamedQuery query = JdbcUtil.prepareNamedQuery(mockConnection, "SELECT :id", (connection, sql) -> {
            assertSame(mockConnection, connection);
            assertEquals("SELECT ?", sql);
            return mockPreparedStatement;
        })) {
            query.setLong("id", 17L);
        }

        verify(mockPreparedStatement).setLong(1, 17L);
        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    // ---- Large Result Preparation & Fetch Property Restoration ----

    @Test
    void largeResultConfigurationPreservesNegativeFetchSize() throws SQLException {
        final Connection conn = mock(Connection.class);
        final PreparedStatement streamingStmt = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(streamingStmt);
        when(streamingStmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);

        try (PreparedQuery pq = JdbcUtil.prepareQueryForLargeResult(conn, "SELECT 1")) {
            verify(streamingStmt).setFetchDirection(ResultSet.FETCH_FORWARD);
            verify(streamingStmt, never()).setFetchSize(anyInt());
        }

        final PreparedStatement defaultStmt = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(defaultStmt);
        when(defaultStmt.getFetchSize()).thenReturn(0);

        try (PreparedQuery pq = JdbcUtil.prepareQueryForLargeResult(conn, "SELECT 1")) {
            verify(defaultStmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        }
    }

    @Test
    void prepareForLargeResultRestoresStatementFetchPropertiesOnClose() throws SQLException {
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final AtomicInteger fetchDirection = new AtomicInteger(ResultSet.FETCH_REVERSE);
        final AtomicInteger fetchSize = new AtomicInteger(17);

        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.getFetchDirection()).thenAnswer(inv -> fetchDirection.get());
        when(stmt.getFetchSize()).thenAnswer(inv -> fetchSize.get());
        doAnswer(inv -> {
            fetchDirection.set(inv.getArgument(0));
            return null;
        }).when(stmt).setFetchDirection(anyInt());
        doAnswer(inv -> {
            fetchSize.set(inv.getArgument(0));
            return null;
        }).when(stmt).setFetchSize(anyInt());

        try (PreparedQuery pq = JdbcUtil.prepareQueryForLargeResult(conn, "SELECT 1")) {
            assertEquals(ResultSet.FETCH_FORWARD, fetchDirection.get());
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize.get());
        }
        assertEquals(ResultSet.FETCH_REVERSE, fetchDirection.get());
        assertEquals(17, fetchSize.get());

        try (NamedQuery nq = JdbcUtil.prepareNamedQueryForLargeResult(conn, ParsedSql.parse("SELECT :id"))) {
            assertEquals(ResultSet.FETCH_FORWARD, fetchDirection.get());
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize.get());
        }
        assertEquals(ResultSet.FETCH_REVERSE, fetchDirection.get());
        assertEquals(17, fetchSize.get());
    }

    // ---- prepareStmt / prepareCall & Close Failure Precedence ----

    @Test
    void prepareWithArguments_returnsOpenStatementsWithTypedParameters() throws SQLException {
        try (var prepared = JdbcUtil.prepareStmt(mockConnection, "SELECT ?, ?", 3, "three");
             var callable = JdbcUtil.prepareCall(mockConnection, "{call sample(?, ?)}", 4L, null)) {
            assertSame(mockPreparedStatement, prepared);
            assertSame(mockCallableStatement, callable);
            verify(prepared).setInt(1, 3);
            verify(prepared).setString(2, "three");
            verify(callable).setLong(1, 4L);
            verify(callable).setObject(2, null);
            verify(prepared, never()).close();
            verify(callable, never()).close();
        }
        verify(mockConnection, never()).close();
    }

    @Test
    void prepareCall_bindAndCloseFailures_preserveTheOriginalException() throws SQLException {
        final SQLException bind = new SQLException("cannot bind");
        final SQLException close = new SQLException("cannot close");
        doThrow(bind).when(mockCallableStatement).setLong(1, 4L);
        doThrow(close).when(mockCallableStatement).close();

        assertSame(bind, assertThrows(SQLException.class, () -> JdbcUtil.prepareCall(mockConnection, "{call sample(?)}", 4L)));
        assertSame(close, bind.getSuppressed()[0]);
        verify(mockCallableStatement).close();
        verify(mockConnection, never()).close();
    }

    @ParameterizedTest
    @CsvSource({ "statement,oom", "statement,soe", "statement,ordinary", "call,oom", "call,soe", "call,ordinary", "batchStatement,oom", "batchStatement,soe",
            "batchStatement,ordinary", "batchCall,oom", "batchCall,soe", "batchCall,ordinary" })
    void closeFailureAfterABindingFailureKeepsBothAndLetsAVmErrorWin(final String path, final String closeFailureKind) throws SQLException {
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final CallableStatement call = mock(CallableStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(conn.prepareCall(anyString())).thenReturn(call);

        final SQLException addBatchFailure = new SQLException("addBatch");
        doThrow(addBatchFailure).when(stmt).addBatch();
        doThrow(addBatchFailure).when(call).addBatch();

        final Throwable closeFailure = switch (closeFailureKind) {
            case "oom" -> new OutOfMemoryError("close");
            case "soe" -> new StackOverflowError("close");
            default -> new SQLException("close");
        };
        doThrow(closeFailure).when(stmt).close();
        doThrow(closeFailure).when(call).close();

        final String sql = "UPDATE t SET a = ?, b = ?";
        final Throwable thrown = assertThrows(Throwable.class, () -> {
            switch (path) {
                case "statement" -> JdbcUtil.prepareStmt(conn, sql, 1);
                case "call" -> JdbcUtil.prepareCall(conn, sql, 1);
                case "batchStatement" -> JdbcUtil.prepareBatchStmt(conn, "UPDATE t SET a = ?", List.of(1, 2));
                default -> JdbcUtil.prepareBatchCall(conn, "UPDATE t SET a = ?", List.of(1, 2));
            }
        });

        final Throwable bindingFailure;
        if (closeFailure instanceof VirtualMachineError) {
            assertSame(closeFailure, thrown);
            assertEquals(1, closeFailure.getSuppressed().length);
            bindingFailure = closeFailure.getSuppressed()[0];
        } else {
            bindingFailure = thrown;
            assertEquals(List.of(closeFailure), List.of(bindingFailure.getSuppressed()));
        }

        if (path.startsWith("batch")) {
            assertSame(addBatchFailure, bindingFailure);
        } else {
            assertInstanceOf(IllegalArgumentException.class, bindingFailure);
        }

        verify(path.endsWith("all") ? call : stmt, times(1)).close();
    }

    // ---- Undelivered Query Handle Ownership & Cleanup ----

    private void stubPayloadRows(final Object first, final Object second) throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("payload");
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(first, second);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void failureReleasesOnlyHandlesThatWereNotBoundInputs(final boolean releaseConnection) throws SQLException {
        final Array input = mock(Array.class);
        final Array owned = mock(Array.class);
        stubPayloadRows(input, owned);
        final AssertionError failure = new AssertionError("close");
        if (releaseConnection) {
            doThrow(failure).when(mockConnection).close();
            assertSame(failure, assertThrows(AssertionError.class,
                    () -> JdbcUtil.runIgnoringSpringTransaction(() -> JdbcUtil.executeQuery(mockDataSource, "SELECT :payload", Map.of("payload", input)))));
        } else {
            doThrow(failure).when(mockPreparedStatement).close();
            assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(mockConnection, "SELECT ?", input)));
        }
        verify(input, never()).free();
        verify(owned).free();

        JdbcUtil.releaseUndeliveredHandle(input, failure);
        verify(input).free();
    }

    @Test
    void materializingAnEchoedLobLeavesTheInputOpen() throws SQLException {
        final Blob input = mock(Blob.class);
        stubPayloadRows(input, null);
        when(input.length()).thenReturn(0L);
        JdbcUtil.executeQuery(mockConnection, "SELECT ?", input);
        verify(input, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void failedCursorOrStatementCloseReleasesEachUndeliveredHandleOnce(final boolean cursor) throws SQLException {
        final Array array = mock(Array.class);
        stubPayloadRows(array, array);
        final AssertionError failure = new AssertionError("close");
        final SQLException cleanup = new SQLException("free");
        doThrow(cleanup).when(array).free();
        if (cursor) {
            doThrow(failure).when(mockResultSet).close();
        } else {
            doThrow(failure).when(mockPreparedStatement).close();
        }

        assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(mockConnection, DOCS_SQL)));
        verify(array).free();
        assertSame(cleanup, failure.getSuppressed()[0]);
        verify(mockResultSet).close();
        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void failedStatementCloseReleasesHandlesBeforeReturningTheConnection() throws SQLException {
        final Array array = mock(Array.class);
        stubPayloadRows(array, null);
        final AssertionError failure = new AssertionError("statement close");
        doThrow(failure).when(mockPreparedStatement).close();

        assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(mockDataSource, DOCS_SQL)));
        final var order = inOrder(array, mockConnection);
        order.verify(array).free();
        order.verify(mockConnection).close();
    }

    @Test
    void failedConnectionReleaseAlsoPreventsDelivery() throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        final Array array = mock(Array.class);
        stubPayloadRows(xml, array);
        final AssertionError failure = new AssertionError("release");
        doThrow(failure).when(mockConnection).close();

        assertSame(failure,
                assertThrows(AssertionError.class, () -> JdbcUtil.runIgnoringSpringTransaction(() -> JdbcUtil.executeQuery(mockDataSource, DOCS_SQL))));
        verify(xml).free();
        verify(array).free();
        verify(mockConnection).close();
    }

    @Test
    void successfulDeliveryTransfersOwnershipEvenWhenQuietCloseLogsAnException() throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        stubPayloadRows(xml, null);
        doThrow(new SQLException("close")).when(mockPreparedStatement).close();

        final var result = JdbcUtil.executeQuery(mockConnection, DOCS_SQL);
        assertEquals(2, result.size());
        assertSame(xml, result.get(0, 0));
        verify(xml, never()).free();
    }
}
