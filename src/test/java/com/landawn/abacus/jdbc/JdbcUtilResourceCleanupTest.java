package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerThrowingErrorOn;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.function.TriConsumer;

class JdbcUtilResourceCleanupTest extends JdbcUtilTestSupport {

    @Test
    @SuppressWarnings("deprecation")
    void close_nullIndividualResourcesAreNoOps() {
        assertDoesNotThrow(() -> JdbcUtil.close((ResultSet) null));
        assertDoesNotThrow(() -> JdbcUtil.close((Statement) null));
        assertDoesNotThrow(() -> JdbcUtil.close((Connection) null));
    }

    @Test
    void close_cursorOnlyNeverLooksUpItsOwners() throws SQLException {
        JdbcUtil.close(mockResultSet, false, false);

        verify(mockResultSet).close();
        verify(mockResultSet, never()).getStatement();
        verify(mockConnection, never()).close();
    }

    @Test
    void close_noOwningStatementStillClosesTheCursor() throws SQLException {
        when(mockResultSet.getStatement()).thenReturn(null);

        JdbcUtil.close(mockResultSet, true, true);

        verify(mockResultSet).getStatement();
        verify(mockResultSet).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void closeQuietly_lookupSucceededPropagatesCloseErrorAfterClosingBothOwners() throws SQLException {
        final LinkageError failure = new LinkageError("result close");
        when(mockResultSet.getStatement()).thenReturn(mockPreparedStatement);
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        doThrow(failure).when(mockResultSet).close();

        assertSame(failure, assertThrows(LinkageError.class, () -> JdbcUtil.closeQuietly(mockResultSet, true, true)));
        verify(mockPreparedStatement).close();
        verify(mockConnection).close();
    }

    @Test
    void failingCloseDiagnosticsDoNotPreventRemainingCloses() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement statement = mock(Statement.class);
        final Connection connection = mock(Connection.class);
        doThrow(new SQLException("cursor close")).when(rows).close();
        doThrow(new SQLException("statement close")).when(statement).close();
        final AtomicInteger failures = new AtomicInteger();

        FailingLogAppender.withLoggerFailingOn("Failed to close", failures, () -> JdbcUtil.closeQuietly(rows, statement, connection));

        assertEquals(2, failures.get());
        verify(connection).close();
    }

    @Test
    void lookupWarningCannotStrandAnAlreadyLocatedStatement() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final SQLException lookup = new SQLException("connection lookup");
        final AssertionError diagnostic = new AssertionError("lookup logger");
        final LinkageError close = new LinkageError("statement close");
        when(rows.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenThrow(lookup);
        doThrow(close).when(stmt).close();

        withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to get Statement", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(diagnostic, assertThrows(AssertionError.class, () -> JdbcUtil.closeQuietly(rows, true, true))));

        verify(rows).close();
        verify(stmt).close();
        assertEquals(List.of(lookup, close), List.of(diagnostic.getSuppressed()));
    }

    @Test
    void resultSetCloseWarningDoesNotPreventLaterCloses() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final SQLException failure = new SQLException("cursor close");
        final AssertionError diagnostic = new AssertionError("cursor logger");
        doThrow(failure).when(rows).close();

        withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to close ResultSet", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(diagnostic, assertThrows(AssertionError.class, () -> JdbcUtil.closeQuietly(rows, stmt, conn))));

        verify(stmt).close();
        verify(conn).close();
        assertEquals(List.of(failure), List.of(diagnostic.getSuppressed()));
    }

    @Test
    void statementCloseWarningCannotHideAnEarlierDriverError() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final LinkageError first = new LinkageError("cursor close");
        final SQLException second = new SQLException("statement close");
        final AssertionError diagnostic = new AssertionError("statement logger");
        doThrow(first).when(rows).close();
        doThrow(second).when(stmt).close();

        withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to close Statement", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(first, assertThrows(LinkageError.class, () -> JdbcUtil.closeQuietly(rows, stmt, conn))));

        verify(conn).close();
        assertEquals(List.of(diagnostic), List.of(first.getSuppressed()));
        assertEquals(List.of(second), List.of(diagnostic.getSuppressed()));
    }

    // close(ResultSet, boolean, boolean) — closeConnection without closeStatement throws (line 1052).
    @Test
    public void testClose_ResultSetBooleanFlags_InvalidConfig_Throws() {
        ResultSet rs = mock(ResultSet.class);

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.close(rs, false, true));
    }

    // close(ResultSet, boolean, boolean) — null rs short-circuits.
    @Test
    public void testClose_ResultSetBooleanFlags_NullResultSet_NoOp() {
        assertDoesNotThrow(() -> JdbcUtil.close((ResultSet) null, true, true));
    }

    @Test
    void loggingACleanupWarningCannotDiscardSuccessfulUpdateOrBatchCounts() throws SQLException {
        final AtomicInteger failures = new AtomicInteger();
        when(mockPreparedStatement.executeUpdate()).thenReturn(3);
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 2 });
        doThrow(new SQLException("clear parameters")).when(mockPreparedStatement).clearParameters();
        doThrow(new SQLException("clear batch")).when(mockPreparedStatement).clearBatch();

        FailingLogAppender.withLoggerFailingOn("Failed to clear", failures, () -> assertDoesNotThrow(() -> {
            assertEquals(3, JdbcUtil.executeUpdate(mockPreparedStatement));
            assertArrayEquals(new int[] { 1, 2 }, JdbcUtil.executeBatch(mockPreparedStatement));
        }));

        assertEquals(2, failures.get());
    }

    @Test
    void fatalParameterClearWarningPreservesTheDriverFailure() throws SQLException {
        for (final boolean batch : List.of(false, true)) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final SQLException clear = new SQLException("driver clear failed");
            final AssertionError diagnostic = new AssertionError("warning failed");
            if (batch) {
                doThrow(clear).when(stmt).clearBatch();
            } else {
                doThrow(clear).when(stmt).clearParameters();
            }

            withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to clear", new AtomicInteger(), () -> diagnostic, () -> {
                assertSame(diagnostic, assertThrows(AssertionError.class, () -> {
                    if (batch) {
                        JdbcUtil.executeBatch(stmt);
                    } else {
                        JdbcUtil.executeUpdate(stmt);
                    }
                }));
                assertEquals(List.of(clear), List.of(diagnostic.getSuppressed()));
            });
        }
    }

    @Test
    public void testCloseResultSet() throws SQLException {
        assertDoesNotThrow(() -> JdbcUtil.close(mockResultSet));
        verify(mockResultSet).close();
    }

    @Test
    public void testCloseResultSetWithStatement() throws SQLException {
        when(mockResultSet.getStatement()).thenReturn(mockStatement);

        assertDoesNotThrow(() -> JdbcUtil.close(mockResultSet, true));

        verify(mockResultSet).close();
        verify(mockStatement).close();
    }

    @Test
    public void testCloseResultSetWithStatementAndConnection() throws SQLException {
        when(mockResultSet.getStatement()).thenReturn(mockStatement);
        when(mockStatement.getConnection()).thenReturn(mockConnection);

        assertDoesNotThrow(() -> JdbcUtil.close(mockResultSet, true, true));

        verify(mockResultSet).close();
        verify(mockStatement).close();
        verify(mockConnection).close();
    }

    @Test
    public void testCloseStatement() throws SQLException {
        assertDoesNotThrow(() -> JdbcUtil.close(mockStatement));
        verify(mockStatement).close();
    }

    @Test
    public void testCloseConnection() throws SQLException {
        assertDoesNotThrow(() -> JdbcUtil.close(mockConnection));
        verify(mockConnection).close();
    }

    @Test
    public void testCloseResultSetAndStatement() throws SQLException {
        assertDoesNotThrow(() -> JdbcUtil.close(mockResultSet, mockStatement));
        verify(mockResultSet).close();
        verify(mockStatement).close();
    }

    @Test
    public void testCloseStatementAndConnection() throws SQLException {
        assertDoesNotThrow(() -> JdbcUtil.close(mockStatement, mockConnection));
        verify(mockStatement).close();
        verify(mockConnection).close();
    }

    @Test
    public void testCloseAll() throws SQLException {
        assertDoesNotThrow(() -> JdbcUtil.close(mockResultSet, mockStatement, mockConnection));
        verify(mockResultSet).close();
        verify(mockStatement).close();
        verify(mockConnection).close();
    }

    // close(ResultSet) wraps SQLException as UncheckedSQLException (line 988).
    @Test
    public void testClose_ResultSet_WrapsSQLException() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        doThrow(new SQLException("boom")).when(rs).close();

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.close(rs));
    }

    // close(ResultSet, boolean, boolean) — getStatement throws SQLException (line 1071).
    @Test
    public void testClose_ResultSetBooleanFlags_GetStatementThrows_WrapsSQLException() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getStatement()).thenThrow(new SQLException("getStatement failed"));

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.close(rs, true, false));
    }

    @Test
    public void testClose_ResultSetBooleanFlags_PreservesLookupFailureWhenCloseAlsoFails() throws SQLException {
        final SQLException lookupFailure = new SQLException("getStatement failed");
        final SQLException closeFailure = new SQLException("close failed");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getStatement()).thenThrow(lookupFailure);
        doThrow(closeFailure).when(rs).close();

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(rs, true, false));
        assertSame(lookupFailure, thrown.getCause());
        assertArrayEquals(new Throwable[] { closeFailure }, thrown.getCause().getSuppressed());
    }

    @Test
    public void testClose_ResultSetBooleanFlags_CleansUpAfterUncheckedLookupFailure() throws SQLException {
        final IllegalStateException lookupFailure = new IllegalStateException("getStatement failed");
        final SQLException closeFailure = new SQLException("close failed");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getStatement()).thenThrow(lookupFailure);
        doThrow(closeFailure).when(rs).close();

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.close(rs, true, false));

        assertSame(lookupFailure, thrown);
        assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
        verify(rs).close();
    }

    // close(Statement) wraps SQLException (line 1108).
    @Test
    public void testClose_Statement_WrapsSQLException() throws SQLException {
        Statement stmt = mock(Statement.class);
        doThrow(new SQLException("boom")).when(stmt).close();

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.close(stmt));
    }

    // close(Connection) wraps SQLException (line 1145).
    @Test
    @SuppressWarnings("deprecation")
    public void testClose_Connection_WrapsSQLException() throws SQLException {
        Connection conn = mock(Connection.class);
        doThrow(new SQLException("boom")).when(conn).close();

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.close(conn));
    }

    // close(rs, stmt) — rs.close() throws (line 1186).
    @Test
    public void testClose_ResultSetStatement_RsThrows_WrapsSQLException() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        Statement stmt = mock(Statement.class);
        doThrow(new SQLException("rs boom")).when(rs).close();

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.close(rs, stmt));
    }

    // close(rs, stmt) — stmt.close() throws (line 1193).
    @Test
    public void testClose_ResultSetStatement_StmtThrows_WrapsSQLException() throws SQLException {
        Statement stmt = mock(Statement.class);
        doThrow(new SQLException("stmt boom")).when(stmt).close();

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.close((ResultSet) null, stmt));
    }

    // close(stmt, conn) — stmt.close() throws (line 1230).
    @Test
    public void testClose_StatementConnection_StmtThrows_WrapsSQLException() throws SQLException {
        Statement stmt = mock(Statement.class);
        Connection conn = mock(Connection.class);
        doThrow(new SQLException("stmt boom")).when(stmt).close();

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.close(stmt, conn));
    }

    // close(stmt, conn) — conn.close() throws when stmt is null (line 1237).
    @Test
    public void testClose_StatementConnection_ConnThrows_WrapsSQLException() throws SQLException {
        Connection conn = mock(Connection.class);
        doThrow(new SQLException("conn boom")).when(conn).close();

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.close((Statement) null, conn));
    }

    // close(rs, stmt, conn) — rs.close() throws (line 1276).
    @Test
    public void testClose_RsStmtConn_RsThrows_WrapsSQLException() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        doThrow(new SQLException("rs boom")).when(rs).close();

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.close(rs, null, null));
    }

    // close(rs, stmt, conn) — stmt.close() throws (line 1283).
    @Test
    public void testClose_RsStmtConn_StmtThrows_WrapsSQLException() throws SQLException {
        Statement stmt = mock(Statement.class);
        doThrow(new SQLException("stmt boom")).when(stmt).close();

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.close((ResultSet) null, stmt, (Connection) null));
    }

    // close(rs, stmt, conn) — conn.close() throws (line 1290).
    @Test
    public void testClose_RsStmtConn_ConnThrows_WrapsSQLException() throws SQLException {
        Connection conn = mock(Connection.class);
        doThrow(new SQLException("conn boom")).when(conn).close();

        assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class, () -> JdbcUtil.close((ResultSet) null, (Statement) null, conn));
    }

    // BUG FIX: When close(ResultSet, Statement) encounters failures for both resources,
    // the first exception must be thrown with the second one attached via addSuppressed.
    // The previous implementation silently lost the ResultSet close error when the
    // Statement close also failed.
    @Test
    @Tag("2025")
    @DisplayName("close(ResultSet, Statement): preserves first exception with second suppressed when both throw")
    public void testClose_ResultSetStatement_BothThrow_FirstExceptionWithSecondSuppressed() throws SQLException {
        final SQLException rsEx = new SQLException("rs boom");
        final SQLException stmtEx = new SQLException("stmt boom");

        final ResultSet rs = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        doThrow(rsEx).when(rs).close();
        doThrow(stmtEx).when(stmt).close();

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(rs, stmt));
        assertEquals(rsEx, thrown.getCause(), "primary exception should be from ResultSet.close()");
        assertEquals(1, thrown.getCause().getSuppressed().length, "should have one suppressed exception");
        assertEquals(stmtEx, thrown.getCause().getSuppressed()[0], "suppressed exception should be from Statement.close()");
    }

    // BUG FIX: When close(Statement, Connection) encounters failures for both resources,
    // the first exception must be thrown with the second one attached via addSuppressed.
    @Test
    @Tag("2025")
    @DisplayName("close(Statement, Connection): preserves first exception with second suppressed when both throw")
    public void testClose_StatementConnection_BothThrow_FirstExceptionWithSecondSuppressed() throws SQLException {
        final SQLException stmtEx = new SQLException("stmt boom");
        final SQLException connEx = new SQLException("conn boom");

        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        doThrow(stmtEx).when(stmt).close();
        doThrow(connEx).when(conn).close();

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(stmt, conn));
        assertEquals(stmtEx, thrown.getCause(), "primary exception should be from Statement.close()");
        assertEquals(1, thrown.getCause().getSuppressed().length, "should have one suppressed exception");
        assertEquals(connEx, thrown.getCause().getSuppressed()[0], "suppressed exception should be from Connection.close()");
    }

    // BUG FIX: When close(ResultSet, Statement, Connection) encounters failures for all three resources,
    // the first exception (from ResultSet) must be thrown with the remaining two attached via addSuppressed.
    @Test
    @Tag("2025")
    @DisplayName("close(ResultSet, Statement, Connection): preserves first exception with all others suppressed when all throw")
    public void testClose_ResultSetStatementConnection_AllThrow_PreservesFirstWithRestSuppressed() throws SQLException {
        final SQLException rsEx = new SQLException("rs boom");
        final SQLException stmtEx = new SQLException("stmt boom");
        final SQLException connEx = new SQLException("conn boom");

        final ResultSet rs = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        doThrow(rsEx).when(rs).close();
        doThrow(stmtEx).when(stmt).close();
        doThrow(connEx).when(conn).close();

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(rs, stmt, conn));
        assertEquals(rsEx, thrown.getCause(), "primary exception should be from ResultSet.close()");
        assertEquals(2, thrown.getCause().getSuppressed().length, "should have two suppressed exceptions");
        assertEquals(stmtEx, thrown.getCause().getSuppressed()[0], "first suppressed should be from Statement.close()");
        assertEquals(connEx, thrown.getCause().getSuppressed()[1], "second suppressed should be from Connection.close()");
    }

    @Test
    @DisplayName("close(ResultSet, Statement): an unchecked ResultSet failure does not skip Statement.close()")
    public void testClose_ResultSetStatement_UncheckedFailureStillClosesStatement() throws SQLException {
        final IllegalStateException rsEx = new IllegalStateException("rs runtime failure");
        final SQLException stmtEx = new SQLException("stmt SQL failure");
        final ResultSet rs = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        doThrow(rsEx).when(rs).close();
        doThrow(stmtEx).when(stmt).close();

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.close(rs, stmt));

        assertSame(rsEx, thrown);
        assertArrayEquals(new Throwable[] { stmtEx }, thrown.getSuppressed());
        verify(stmt).close();
    }

    @Test
    @DisplayName("close(Statement, Connection): an Error from Statement.close() does not skip Connection.close()")
    public void testClose_StatementConnection_ErrorStillClosesConnection() throws SQLException {
        final AssertionError stmtError = new AssertionError("stmt error");
        final IllegalStateException connEx = new IllegalStateException("conn runtime failure");
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        doThrow(stmtError).when(stmt).close();
        doThrow(connEx).when(conn).close();

        final AssertionError thrown = assertThrows(AssertionError.class, () -> JdbcUtil.close(stmt, conn));

        assertSame(stmtError, thrown);
        assertArrayEquals(new Throwable[] { connEx }, thrown.getSuppressed());
        verify(conn).close();
    }

    @Test
    @DisplayName("close(ResultSet, true, true): an unchecked close failure does not leak its Statement or Connection")
    public void testClose_ResultSetBooleanFlags_UncheckedCloseFailureStillClosesOwners() throws SQLException {
        final IllegalStateException rsEx = new IllegalStateException("rs runtime failure");
        final ResultSet rs = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        when(rs.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(conn);
        doThrow(rsEx).when(rs).close();

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.close(rs, true, true));

        assertSame(rsEx, thrown);
        verify(stmt).close();
        verify(conn).close();
    }

    @Test
    @DisplayName("close overloads preserve a reused SQLException instead of attempting self-suppression")
    public void testCloseOverloadsDoNotSelfSuppressReusedException() throws SQLException {
        final SQLException resultSetStatementFailure = new SQLException("shared result-set/statement failure");
        final ResultSet rs1 = mock(ResultSet.class);
        final Statement stmt1 = mock(Statement.class);
        doThrow(resultSetStatementFailure).when(rs1).close();
        doThrow(resultSetStatementFailure).when(stmt1).close();

        final UncheckedSQLException rsStmtThrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(rs1, stmt1));
        assertSame(resultSetStatementFailure, rsStmtThrown.getCause());
        assertEquals(0, resultSetStatementFailure.getSuppressed().length);

        final SQLException statementConnectionFailure = new SQLException("shared statement/connection failure");
        final Statement stmt2 = mock(Statement.class);
        final Connection conn2 = mock(Connection.class);
        doThrow(statementConnectionFailure).when(stmt2).close();
        doThrow(statementConnectionFailure).when(conn2).close();

        final UncheckedSQLException stmtConnThrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(stmt2, conn2));
        assertSame(statementConnectionFailure, stmtConnThrown.getCause());
        assertEquals(0, statementConnectionFailure.getSuppressed().length);

        final SQLException allResourcesFailure = new SQLException("shared three-resource failure");
        final ResultSet rs3 = mock(ResultSet.class);
        final Statement stmt3 = mock(Statement.class);
        final Connection conn3 = mock(Connection.class);
        doThrow(allResourcesFailure).when(rs3).close();
        doThrow(allResourcesFailure).when(stmt3).close();
        doThrow(allResourcesFailure).when(conn3).close();

        final UncheckedSQLException allThrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(rs3, stmt3, conn3));
        assertSame(allResourcesFailure, allThrown.getCause());
        assertEquals(0, allResourcesFailure.getSuppressed().length);
        verify(rs3).close();
        verify(stmt3).close();
        verify(conn3).close();
    }

    // BUG FIX: a driver or wrapper can throw a checked exception its close() does not declare (Kotlin, Lombok @SneakyThrows).
    // Not caught, it escaped at once from the multi-resource close overloads, and the later resources were never closed.
    // Every close is attempted now; such a failure is rethrown wrapped in IllegalStateException (its cause).
    @Test
    public void testCloseOverloads_UndeclaredCheckedCloseFailureStillClosesTheOtherResources() throws SQLException {
        final Exception undeclared = new Exception("undeclared checked close failure");

        final ResultSet rs = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            throw undeclared;
        }).when(rs).close();
        assertSame(undeclared, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(rs, stmt)).getCause());
        verify(stmt).close();

        final Statement stmt2 = mock(Statement.class);
        final Connection conn2 = mock(Connection.class);
        final SQLException connFailure = new SQLException("conn close failure");
        org.mockito.Mockito.doAnswer(invocation -> {
            throw undeclared;
        }).when(stmt2).close();
        doThrow(connFailure).when(conn2).close();
        final IllegalStateException thrown2 = assertThrows(IllegalStateException.class, () -> JdbcUtil.close(stmt2, conn2));
        assertSame(undeclared, thrown2.getCause());
        verify(conn2).close();

        final ResultSet rs3 = mock(ResultSet.class);
        final Statement stmt3 = mock(Statement.class);
        final Connection conn3 = mock(Connection.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            throw undeclared;
        }).when(rs3).close();
        assertSame(undeclared, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(rs3, stmt3, conn3)).getCause());
        verify(stmt3).close();
        verify(conn3).close();

        // A later undeclared failure is suppressed on the first one, as any other close failure.
        final ResultSet rs4 = mock(ResultSet.class);
        final Statement stmt4 = mock(Statement.class);
        final SQLException rsFailure = new SQLException("rs close failure");
        doThrow(rsFailure).when(rs4).close();
        org.mockito.Mockito.doAnswer(invocation -> {
            throw undeclared;
        }).when(stmt4).close();
        assertSame(rsFailure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(rs4, stmt4)).getCause());
        assertArrayEquals(new Throwable[] { undeclared }, rsFailure.getSuppressed());
    }

    // BUG FIX: close(ResultSet, true, true) let an undeclared checked exception from rs.getStatement() escape before any close,
    // so the result set itself was never closed.
    @Test
    public void testClose_ResultSetBooleanFlags_UndeclaredCheckedLookupFailureStillClosesResultSet() throws SQLException {
        final Exception undeclared = new Exception("undeclared checked lookup failure");
        final ResultSet rs = mock(ResultSet.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            throw undeclared;
        }).when(rs).getStatement();

        assertSame(undeclared, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(rs, true, true)).getCause());
        verify(rs).close();

        // The statement located before a failing getConnection() is closed too.
        final ResultSet rs2 = mock(ResultSet.class);
        final Statement stmt2 = mock(Statement.class);
        when(rs2.getStatement()).thenReturn(stmt2);
        org.mockito.Mockito.doAnswer(invocation -> {
            throw undeclared;
        }).when(stmt2).getConnection();

        assertSame(undeclared, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(rs2, true, true)).getCause());
        verify(rs2).close();
        verify(stmt2).close();
    }

    // BUG FIX: closeQuietly(ResultSet, true, true) closed the resources in a finally block, so an Error from closing the
    // result set replaced an Error thrown while locating its statement. The lookup Error is primary now, the close Error
    // suppressed on it.
    @Test
    public void testCloseQuietly_ResultSetFlags_LookupErrorStaysPrimaryWhenCloseAlsoThrowsError() throws SQLException {
        final LinkageError lookupError = new LinkageError("getStatement");
        final AssertionError closeError = new AssertionError("rs close");
        final ResultSet rs = mock(ResultSet.class);
        doThrow(lookupError).when(rs).getStatement();
        doThrow(closeError).when(rs).close();

        assertSame(lookupError, assertThrows(LinkageError.class, () -> JdbcUtil.closeQuietly(rs, true, true)));
        assertArrayEquals(new Throwable[] { closeError }, lookupError.getSuppressed());
        verify(rs).close();

        // An Error from getConnection(): the statement located before it is closed too.
        final LinkageError connLookupError = new LinkageError("getConnection");
        final ResultSet rs2 = mock(ResultSet.class);
        final Statement stmt2 = mock(Statement.class);
        when(rs2.getStatement()).thenReturn(stmt2);
        doThrow(connLookupError).when(stmt2).getConnection();

        assertSame(connLookupError, assertThrows(LinkageError.class, () -> JdbcUtil.closeQuietly(rs2, true, true)));
        verify(rs2).close();
        verify(stmt2).close();
    }

    @Test
    public void testCloseQuietly_InvalidFlags() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.closeQuietly(mockResultSet, false, true));
    }

    @Test
    public void testCloseQuietly_NullResultSetWithFlags() {
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly((ResultSet) null, true, true));
    }

    // closeQuietly(Statement, Connection) — both null is no-op (lines 1517-1519).
    @Test
    public void testCloseQuietly_StatementConnection_NullSafe() {
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly((Statement) null, (Connection) null));
    }

    @Test
    public void testCloseQuietly() throws SQLException {
        doThrow(new SQLException("simulated")).when(mockResultSet).close();
        // closeQuietly must swallow the SQLException instead of propagating it
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(mockResultSet));
        verify(mockResultSet).close();
    }

    @Test
    public void testCloseQuietlyWithStatement() throws SQLException {
        when(mockResultSet.getStatement()).thenReturn(mockStatement);
        // closeQuietly with closeStatement=true must close both resources without throwing
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(mockResultSet, true));
        verify(mockResultSet).close();
        verify(mockStatement).close();
    }

    @Test
    public void testCloseQuietlyAll() throws SQLException {
        doThrow(new SQLException("rs")).when(mockResultSet).close();
        doThrow(new SQLException("stmt")).when(mockStatement).close();
        doThrow(new SQLException("conn")).when(mockConnection).close();

        // All three SQLExceptions must be swallowed
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(mockResultSet, mockStatement, mockConnection));
        // Verify close was attempted on every resource despite earlier failures
        verify(mockResultSet).close();
        verify(mockStatement).close();
        verify(mockConnection).close();
    }

    // BUG FIX: an Error from an earlier close (e.g. a driver's LinkageError) escaped at once, so the statement and the
    // connection were never closed. Every close is attempted now; the first Error is rethrown, later ones suppressed.
    @Test
    public void testCloseQuietlyAll_ErrorStillClosesRemainingResources() throws SQLException {
        final LinkageError rsFailure = new LinkageError("rs");
        final AssertionError connFailure = new AssertionError("conn");
        doThrow(rsFailure).when(mockResultSet).close();
        doThrow(new SQLException("stmt")).when(mockStatement).close();
        doThrow(connFailure).when(mockConnection).close();

        final LinkageError thrown = assertThrows(LinkageError.class, () -> JdbcUtil.closeQuietly(mockResultSet, mockStatement, mockConnection));

        assertSame(rsFailure, thrown);
        assertArrayEquals(new Throwable[] { connFailure }, thrown.getSuppressed());
        verify(mockResultSet).close();
        verify(mockStatement).close();
        verify(mockConnection).close();

        // closeQuietly(Statement, Connection) delegates: the connection is closed after a statement Error too.
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final LinkageError stmtFailure = new LinkageError("stmt");
        doThrow(stmtFailure).when(stmt).close();

        assertSame(stmtFailure, assertThrows(LinkageError.class, () -> JdbcUtil.closeQuietly(stmt, conn)));
        verify(conn).close();
    }

    // BUG FIX: a sneaky-thrown Throwable that is neither an Exception nor an Error escaped the quiet closes. From getStatement()
    // it skipped every close (closeQuietly(ResultSet, boolean, boolean) no longer closed in a finally block), and from an
    // earlier close() the later ones. It is logged as the other close failures are.
    @Test
    public void testCloseQuietly_RawThrowableStillClosesEveryResource() throws SQLException {
        final Throwable raw = new Throwable("raw throwable");

        final ResultSet rs = mock(ResultSet.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            throw raw;
        }).when(rs).getStatement();
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(rs, true, true));
        verify(rs).close();

        final ResultSet rs2 = mock(ResultSet.class);
        final Statement stmt2 = mock(Statement.class);
        final Connection conn2 = mock(Connection.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            throw raw;
        }).when(rs2).close();
        org.mockito.Mockito.doAnswer(invocation -> {
            throw raw;
        }).when(stmt2).close();
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(rs2, stmt2, conn2));
        verify(stmt2).close();
        verify(conn2).close();
    }

    // closeQuietly(ResultSet, boolean, boolean) validates flags and discovers statement/connection handles.
    @Test
    public void testCloseQuietly_ResultSetFlags() throws SQLException {
        when(mockResultSet.getStatement()).thenReturn(mockStatement);
        when(mockStatement.getConnection()).thenReturn(mockConnection);

        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(mockResultSet, true, true));

        verify(mockResultSet).getStatement();
        verify(mockStatement).getConnection();
        verify(mockResultSet).close();
        verify(mockStatement).close();
        verify(mockConnection).close();
    }

    // Test closeQuietly with statement+connection flag and exception getting statement
    @Test
    public void testCloseQuietlyWithStatementAndConnection_StatementSQLException() throws SQLException {
        doThrow(new SQLException("getStatement failed")).when(mockResultSet).getStatement();
        // Should not throw even when getStatement() fails
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(mockResultSet, true, true));
    }

    // closeQuietly must stay quiet when the statement lookup fails with an unchecked exception, and still close rs.
    @Test
    public void testCloseQuietlyWithStatementAndConnection_StatementRuntimeException() throws SQLException {
        doThrow(new IllegalStateException("getStatement failed")).when(mockResultSet).getStatement();

        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(mockResultSet, true, true));
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(mockResultSet, true));
        verify(mockResultSet, org.mockito.Mockito.times(2)).close();
    }

    // Test closeQuietly(rs, stmt, conn) convenience method
    @Test
    public void testCloseQuietlyStatement() throws SQLException {
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(mockStatement));
        verify(mockStatement).close();
    }

    @Test
    public void testCloseQuietlyConnection() throws SQLException {
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(mockConnection));
        verify(mockConnection).close();
    }

    // closeQuietly ResultSet flags - closeResultSet without closeStatement is valid
    @Test
    public void testCloseQuietly_CloseRsWithoutStmt_Valid() throws SQLException {
        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(mockResultSet, false));
    }

    // closeQuietly(Statement, Connection) — both throw, neither propagates.
    @Test
    public void testCloseQuietly_StatementConnection_BothThrow_Suppressed() throws SQLException {
        Statement stmt = mock(Statement.class);
        Connection conn = mock(Connection.class);
        doThrow(new SQLException("stmt")).when(stmt).close();
        doThrow(new SQLException("conn")).when(conn).close();

        assertDoesNotThrow(() -> JdbcUtil.closeQuietly(stmt, conn));
    }

    //    @Test
    //    public void testGetUpdatePropNames() {
    //        class TestEntity {
    //            @Id
    //            private Long id;
    //            private String name;
    //            @NonUpdatable
    //            private String createdDate;
    //
    //            public Long getId() { return id; }
    //            public void setId(Long id) { this.id = id; }
    //            public String getName() { return name; }
    //            public void setName(String name) { this.name = name; }
    //            public String getCreatedDate() { return createdDate; }
    //            public void setCreatedDate(String createdDate) { this.createdDate = createdDate; }
    //        }
    //
    //        Collection<String> propNames = JdbcUtil.getUpdatePropNames(TestEntity.class);
    //
    //        assertNotNull(propNames);
    //        assertTrue(propNames.contains("name"));
    //        assertFalse(propNames.contains("id"));
    //        assertFalse(propNames.contains("createdDate"));
    //    }

    @Test
    public void testBlob2String() throws SQLException {
        String data = "test blob data";
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        when(mockBlob.length()).thenReturn((long) bytes.length);
        when(mockBlob.getBytes(1, bytes.length)).thenReturn(bytes);

        String result = JdbcUtil.blobToString(mockBlob);
        assertEquals(data, result);
        verify(mockBlob).free();
    }

    @Test
    public void testBlob2StringWithCharset() throws SQLException {
        String data = "test blob data";
        byte[] bytes = data.getBytes(StandardCharsets.ISO_8859_1);
        when(mockBlob.length()).thenReturn((long) bytes.length);
        when(mockBlob.getBytes(1, bytes.length)).thenReturn(bytes);

        String result = JdbcUtil.blobToString(mockBlob, StandardCharsets.ISO_8859_1);
        assertEquals(data, result);
        verify(mockBlob).free();
    }

    // blobToString edge cases
    @Test
    public void testBlob2String_NullBlob() throws SQLException {
        assertNull(JdbcUtil.blobToString(null));
    }

    @Test
    public void testBlob2String_NullBlobWithCharset() throws SQLException {
        assertNull(JdbcUtil.blobToString(null, StandardCharsets.UTF_8));
    }

    @Test
    public void testBlob2String_PreservesReadFailureWhenFreeAlsoFails() throws SQLException {
        final SQLException readFailure = new SQLException("read failed");
        final SQLException freeFailure = new SQLException("free failed");
        when(mockBlob.length()).thenThrow(readFailure);
        doThrow(freeFailure).when(mockBlob).free();

        final SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.blobToString(mockBlob));
        assertSame(readFailure, thrown);
        assertArrayEquals(new Throwable[] { freeFailure }, thrown.getSuppressed());
    }

    @Test
    public void testWriteBlobToFile() throws SQLException, IOException {
        File tempFile = File.createTempFile("test", ".tmp");
        tempFile.deleteOnExit();

        byte[] data = "test blob data".getBytes();
        when(mockBlob.getBinaryStream()).thenReturn(new java.io.ByteArrayInputStream(data));

        long written = JdbcUtil.writeBlobToFile(mockBlob, tempFile);
        assertTrue(written > 0);
        verify(mockBlob).free();

        tempFile.delete();
    }

    // writeBlobToFile edge cases
    @Test
    public void testWriteBlobToFile_NullBlob() throws SQLException, IOException {
        assertEquals(0L, JdbcUtil.writeBlobToFile(null, new File("output.txt")));
    }

    @Test
    public void testClob2String() throws SQLException {
        String data = "test clob data";
        when(mockClob.length()).thenReturn((long) data.length());
        when(mockClob.getSubString(1, data.length())).thenReturn(data);

        String result = JdbcUtil.clobToString(mockClob);
        assertEquals(data, result);
        verify(mockClob).free();
    }

    // clobToString edge cases
    @Test
    public void testClob2String_NullClob() throws SQLException {
        assertNull(JdbcUtil.clobToString(null));
    }

    @Test
    public void testWriteClobToFile() throws SQLException, IOException {
        File tempFile = File.createTempFile("test", ".txt");
        tempFile.deleteOnExit();

        String data = "test clob data";
        when(mockClob.getCharacterStream()).thenReturn(new java.io.StringReader(data));

        long written = JdbcUtil.writeClobToFile(mockClob, tempFile);
        assertTrue(written > 0);
        verify(mockClob).free();

        tempFile.delete();
    }

    // writeClobToFile edge cases
    @Test
    public void testWriteClobToFile_NullClob() throws SQLException, IOException {
        assertEquals(0L, JdbcUtil.writeClobToFile(null, new File("output.txt")));
    }

    @ParameterizedTest(name = "blob={0}, opening={1}, same failure on close={2}")
    @CsvSource({ "true, true, false", "true, false, false", "false, true, false", "false, false, false", "true, false, true", "false, false, true" })
    void lobWritePreservesPrimaryFailureAndSuppressesCleanupFailures(final boolean binary, final boolean opening, final boolean repeated,
            @TempDir final Path directory) throws Exception {
        final Exception primary = opening ? new SQLException("LOB stream unavailable") : new IOException("LOB read failed");
        final IOException closeFailure = repeated ? (IOException) primary : new IOException("stream close failed");
        final SQLException freeFailure = new SQLException("LOB free failed");
        if (binary) {
            if (opening) {
                when(mockBlob.getBinaryStream()).thenThrow(primary);
            } else {
                when(mockBlob.getBinaryStream()).thenReturn(new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw (IOException) primary;
                    }

                    @Override
                    public void close() throws IOException {
                        throw closeFailure;
                    }
                });
            }
            doThrow(freeFailure).when(mockBlob).free();
        } else {
            if (opening) {
                when(mockClob.getCharacterStream()).thenThrow(primary);
            } else {
                when(mockClob.getCharacterStream()).thenReturn(new Reader() {
                    @Override
                    public int read(final char[] buffer, final int offset, final int length) throws IOException {
                        throw (IOException) primary;
                    }

                    @Override
                    public void close() throws IOException {
                        throw closeFailure;
                    }
                });
            }
            doThrow(freeFailure).when(mockClob).free();
        }

        final File output = directory.resolve("lob.txt").toFile();
        final Exception thrown = assertThrows(Exception.class, () -> {
            if (binary) {
                JdbcUtil.writeBlobToFile(mockBlob, output);
            } else {
                JdbcUtil.writeClobToFile(mockClob, output);
            }
        });

        assertSame(primary, thrown);
        assertArrayEquals(opening || repeated ? new Throwable[] { freeFailure } : new Throwable[] { closeFailure, freeFailure }, thrown.getSuppressed());
        if (binary) {
            verify(mockBlob).free();
        } else {
            verify(mockClob).free();
        }
    }

    @Test
    void freeBlobAndFreeClobSelfSuppressionDoesNotFalselySetInterruptFlag(@TempDir final Path tempDir) throws Exception {
        try {
            final InterruptedException sharedInterrupted = new InterruptedException("shared-interrupted");

            final Blob blob = mock(Blob.class);
            when(blob.getBinaryStream()).thenAnswer(inv -> sneakyThrow(sharedInterrupted));
            doAnswer(inv -> sneakyThrow(sharedInterrupted)).when(blob).free();

            final Throwable blobThrown = assertThrows(Throwable.class, () -> JdbcUtil.writeBlobToFile(blob, tempDir.resolve("blob.bin").toFile()));
            assertSame(sharedInterrupted, blobThrown);
            assertEquals(0, blobThrown.getSuppressed().length);
            assertFalse(Thread.interrupted(), "self-suppression must NOT set interrupt flag for a still-propagating InterruptedException");

            final Clob clob = mock(Clob.class);
            when(clob.getCharacterStream()).thenAnswer(inv -> sneakyThrow(sharedInterrupted));
            doAnswer(inv -> sneakyThrow(sharedInterrupted)).when(clob).free();

            final Throwable clobThrown = assertThrows(Throwable.class, () -> JdbcUtil.writeClobToFile(clob, tempDir.resolve("clob.txt").toFile()));
            assertSame(sharedInterrupted, clobThrown);
            assertEquals(0, clobThrown.getSuppressed().length);
            assertFalse(Thread.interrupted(), "self-suppression must NOT set interrupt flag for a still-propagating InterruptedException");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void freeQuietlyArraySwallowsUndeclaredCheckedThrowableAndRestoresInterruptWhilePropagatingError() throws Exception {
        try {
            final Method freeQuietly = JdbcUtil.class.getDeclaredMethod("freeQuietly", Array.class);
            freeQuietly.setAccessible(true);

            final Array interruptedArray = mock(Array.class);
            doAnswer(inv -> sneakyThrow(new InterruptedException("array-free-interrupted"))).when(interruptedArray).free();
            freeQuietly.invoke(null, interruptedArray);
            assertTrue(Thread.interrupted(), "undeclared InterruptedException from Array.free() must be swallowed with interrupt restored");

            final Array errorArray = mock(Array.class);
            final AssertionError freeError = new AssertionError("array-free-error");
            doThrow(freeError).when(errorArray).free();
            final InvocationTargetException ite = assertThrows(InvocationTargetException.class, () -> freeQuietly.invoke(null, errorArray));
            assertSame(freeError, ite.getCause(), "non-AbstractMethodError Error from Array.free() must propagate");
        } finally {
            Thread.interrupted();
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable, R> R sneakyThrow(final Throwable t) throws E {
        throw (E) t;
    }

    @Nested
    class ExecutionParameterCleanup {
        @Test
        void successfulQueryKeepsItsResultSetWhenParameterCleanupFailsUnchecked() throws SQLException {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet driverResult = mock(ResultSet.class);
            when(stmt.executeQuery()).thenReturn(driverResult);
            when(driverResult.next()).thenReturn(true);
            when(driverResult.getInt(1)).thenReturn(42);
            doThrow(new IllegalStateException("clear failed")).when(stmt).clearParameters();

            try (ResultSet result = JdbcUtil.executeQuery(stmt)) {
                assertTrue(result.next());
                assertEquals(42, result.getInt(1));
            }

            verify(stmt).clearParameters();
            verify(driverResult).close();
        }

        @Test
        void executionFailuresSurviveUncheckedParameterCleanupForEveryOperation() throws SQLException {
            for (int operation = 0; operation < 4; operation++) {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final SQLException primary = new SQLException("execution failed");
                doThrow(primary).when(stmt).executeQuery();
                doThrow(primary).when(stmt).executeUpdate();
                doThrow(primary).when(stmt).executeLargeUpdate();
                doThrow(primary).when(stmt).execute();
                doThrow(new IllegalStateException("clear failed")).when(stmt).clearParameters();
                final int selectedOperation = operation;

                assertSame(primary, assertThrows(SQLException.class, () -> execute(stmt, selectedOperation)));
                verify(stmt).clearParameters();
            }
        }

        @Test
        void fatalParameterCleanupErrorsStillPropagate() throws SQLException {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final AssertionError failure = new AssertionError("fatal cleanup");
            doThrow(failure).when(stmt).clearParameters();

            assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.clearParameters(stmt, null)));
        }

        @Test
        void successfulUpdateAndExecuteResultsSurviveUncheckedParameterCleanup() throws SQLException {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final long largeCount = (long) Integer.MAX_VALUE + 1;
            when(stmt.executeUpdate()).thenReturn(7);
            when(stmt.executeLargeUpdate()).thenReturn(largeCount);
            when(stmt.execute()).thenReturn(true);
            doThrow(new IllegalStateException("clear failed")).when(stmt).clearParameters();

            assertEquals(7, JdbcUtil.executeUpdate(stmt));
            assertEquals(largeCount, JdbcUtil.executeLargeUpdate(stmt));
            assertTrue(JdbcUtil.execute(stmt));
            verify(stmt, never()).close();
        }

        @Test
        void uncheckedExecutionFailuresSurviveBestEffortParameterCleanup() throws SQLException {
            for (final Throwable primary : new Throwable[] { new IllegalStateException("execution failed"), new AssertionError("execution failed") }) {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                doThrow(primary).when(stmt).execute();
                doThrow(new IllegalStateException("clear failed")).when(stmt).clearParameters();

                assertSame(primary, assertThrows(primary.getClass(), () -> JdbcUtil.execute(stmt)));
                verify(stmt).clearParameters();
            }
        }

        @Test
        void callableStatementsKeepTheirBindingsAndOutRegistrations() throws SQLException {
            final CallableStatement stmt = mock(CallableStatement.class);
            final ResultSet driverResult = mock(ResultSet.class);
            when(stmt.executeQuery()).thenReturn(driverResult);

            JdbcUtil.clearParameters(null, null);
            try (ResultSet result = JdbcUtil.executeQuery(stmt)) {
                JdbcUtil.executeUpdate(stmt);
                JdbcUtil.executeLargeUpdate(stmt);
                JdbcUtil.execute(stmt);
            }

            verify(stmt, never()).clearParameters();
            verify(stmt, never()).close();
            verify(driverResult).close();
        }

        private static Object execute(final PreparedStatement stmt, final int operation) throws SQLException {
            return switch (operation) {
                case 0 -> JdbcUtil.executeQuery(stmt);
                case 1 -> JdbcUtil.executeUpdate(stmt);
                case 2 -> JdbcUtil.executeLargeUpdate(stmt);
                case 3 -> JdbcUtil.execute(stmt);
                default -> throw new AssertionError("Unknown operation: " + operation);
            };
        }
    }

    // ---- Execution Cleanup Error Precedence (SQL Log Handler & Parameter/Batch Clear) ----

    @Nested
    class ExecutionCleanupPrecedence {

        enum ExecutionOp {
            QUERY, UPDATE, LARGE_UPDATE, EXECUTE, BATCH, LARGE_BATCH;

            boolean isBatch() {
                return this == BATCH || this == LARGE_BATCH;
            }

            void stubExecutionFailure(final PreparedStatement stmt, final Throwable failure) throws SQLException {
                switch (this) {
                    case QUERY -> when(stmt.executeQuery()).thenThrow(failure);
                    case UPDATE -> when(stmt.executeUpdate()).thenThrow(failure);
                    case LARGE_UPDATE -> when(stmt.executeLargeUpdate()).thenThrow(failure);
                    case EXECUTE -> when(stmt.execute()).thenThrow(failure);
                    case BATCH -> when(stmt.executeBatch()).thenThrow(failure);
                    case LARGE_BATCH -> when(stmt.executeLargeBatch()).thenThrow(failure);
                }
            }

            void stubSuccess(final PreparedStatement stmt, final ResultSet rs) throws SQLException {
                switch (this) {
                    case QUERY -> when(stmt.executeQuery()).thenReturn(rs);
                    case UPDATE -> when(stmt.executeUpdate()).thenReturn(1);
                    case LARGE_UPDATE -> when(stmt.executeLargeUpdate()).thenReturn(1L);
                    case EXECUTE -> when(stmt.execute()).thenReturn(false);
                    case BATCH -> when(stmt.executeBatch()).thenReturn(new int[] { 1 });
                    case LARGE_BATCH -> when(stmt.executeLargeBatch()).thenReturn(new long[] { 1L });
                }
            }

            void stubCleanupFailure(final PreparedStatement stmt, final Throwable failure) throws SQLException {
                if (isBatch()) {
                    doThrow(failure).when(stmt).clearBatch();
                } else {
                    doThrow(failure).when(stmt).clearParameters();
                }
            }

            void verifyCleanup(final PreparedStatement stmt) throws SQLException {
                if (isBatch()) {
                    verify(stmt).clearBatch();
                } else {
                    verify(stmt).clearParameters();
                }
            }

            Object run(final PreparedStatement stmt) throws SQLException {
                return switch (this) {
                    case QUERY -> JdbcUtil.executeQuery(stmt);
                    case UPDATE -> JdbcUtil.executeUpdate(stmt);
                    case LARGE_UPDATE -> JdbcUtil.executeLargeUpdate(stmt);
                    case EXECUTE -> JdbcUtil.execute(stmt);
                    case BATCH -> JdbcUtil.executeBatch(stmt);
                    case LARGE_BATCH -> JdbcUtil.executeLargeBatch(stmt);
                };
            }
        }

        static java.util.stream.Stream<Arguments> executionOpsWithAndWithoutSqlLogHandling() {
            return Arrays.stream(ExecutionOp.values()).flatMap(op -> java.util.stream.Stream.of(Arguments.of(op, true), Arguments.of(op, false)));
        }

        static java.util.stream.Stream<Arguments> executeQueryCleanupFailures() {
            return java.util.stream.Stream.of(Arguments.of(true, true), Arguments.of(false, true), Arguments.of(false, false));
        }

        private static void withSqlLogHandling(final TriConsumer<String, Long, Long> handler, final Throwables.Runnable<Exception> action) throws Exception {
            final TriConsumer<String, Long, Long> previousHandler = JdbcUtil.getSqlLogHandler();
            final SqlLogConfig previousPerfLogConfig = JdbcUtil.sqlPerfLogThresholdMillis_TL.get();

            JdbcUtilTestSupport.restoreSqlLogHandler(handler);

            if (handler == null) {
                JdbcUtil.setSqlPerfLogThresholdMillis(-1);
            }

            try {
                assertEquals(handler != null, JdbcUtil.isToHandleSqlLog(JdbcUtil.sqlPerfLogConfig()));
                action.run();
            } finally {
                JdbcUtilTestSupport.restoreSqlLogHandler(previousHandler);

                if (previousPerfLogConfig == null) {
                    JdbcUtil.sqlPerfLogThresholdMillis_TL.remove();
                } else {
                    JdbcUtil.sqlPerfLogThresholdMillis_TL.set(previousPerfLogConfig);
                }
            }
        }

        @ParameterizedTest
        @EnumSource(ExecutionOp.class)
        void sqlLogHandlerErrorDoesNotMaskPrimaryExecutionFailureOrSkipCleanup(final ExecutionOp op) throws Exception {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final SQLException primary = new SQLException("driver execution failed");
            final AssertionError handlerError = new AssertionError("handler boom");
            op.stubExecutionFailure(stmt, primary);

            withSqlLogHandling((sql, start, end) -> {
                throw handlerError;
            }, () -> {
                final SQLException caught = assertThrows(SQLException.class, () -> op.run(stmt));
                assertSame(primary, caught);
                assertArrayEquals(new Throwable[] { handlerError }, caught.getSuppressed());
                op.verifyCleanup(stmt);
            });
        }

        @ParameterizedTest(name = "{0}, sqlLogHandling={1}")
        @MethodSource("executionOpsWithAndWithoutSqlLogHandling")
        void cleanupErrorDoesNotMaskPrimaryExecutionFailure(final ExecutionOp op, final boolean sqlLogHandling) throws Exception {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final SQLException primary = new SQLException("driver execution failed");
            final AssertionError cleanupError = new AssertionError("clear boom");
            final AtomicInteger handled = new AtomicInteger();
            op.stubExecutionFailure(stmt, primary);
            op.stubCleanupFailure(stmt, cleanupError);

            withSqlLogHandling(sqlLogHandling ? (sql, start, end) -> handled.incrementAndGet() : null, () -> {
                final SQLException caught = assertThrows(SQLException.class, () -> op.run(stmt));
                assertSame(primary, caught);
                assertArrayEquals(new Throwable[] { cleanupError }, caught.getSuppressed());
                op.verifyCleanup(stmt);
            });

            assertEquals(sqlLogHandling ? 1 : 0, handled.get());
        }

        @ParameterizedTest
        @EnumSource(ExecutionOp.class)
        void sqlLogHandlerAndCleanupErrorsAreBothSuppressedOnPrimaryExecutionFailure(final ExecutionOp op) throws Exception {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final SQLException primary = new SQLException("driver execution failed");
            final AssertionError handlerError = new AssertionError("handler boom");
            final AssertionError cleanupError = new AssertionError("clear boom");
            op.stubExecutionFailure(stmt, primary);
            op.stubCleanupFailure(stmt, cleanupError);

            withSqlLogHandling((sql, start, end) -> {
                throw handlerError;
            }, () -> {
                assertSame(primary, assertThrows(SQLException.class, () -> op.run(stmt)));
                assertArrayEquals(new Throwable[] { handlerError, cleanupError }, primary.getSuppressed());
            });
        }

        @ParameterizedTest
        @EnumSource(ExecutionOp.class)
        void sqlLogHandlerErrorStaysPrimaryOverCleanupErrorAfterSuccessfulExecution(final ExecutionOp op) throws Exception {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet rs = mock(ResultSet.class);
            final LinkageError handlerError = new LinkageError("handler boom");
            final AssertionError cleanupError = new AssertionError("clear boom");
            op.stubSuccess(stmt, rs);
            op.stubCleanupFailure(stmt, cleanupError);

            withSqlLogHandling((sql, start, end) -> {
                throw handlerError;
            }, () -> {
                assertSame(handlerError, assertThrows(Error.class, () -> op.run(stmt)));
                assertArrayEquals(new Throwable[] { cleanupError }, handlerError.getSuppressed());
                op.verifyCleanup(stmt);
                verify(rs, times(op == ExecutionOp.QUERY ? 1 : 0)).close();
            });
        }

        @ParameterizedTest
        @EnumSource(ExecutionOp.class)
        void sqlLogHandlerErrorAfterSuccessfulExecutionKeepsOnlyANonErrorBatchClearingFailure(final ExecutionOp op) throws Exception {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet rs = mock(ResultSet.class);
            final LinkageError handlerError = new LinkageError("handler boom");
            final SQLException cleanupFailure = new SQLException("clear failed");
            op.stubSuccess(stmt, rs);
            op.stubCleanupFailure(stmt, cleanupFailure);

            withSqlLogHandling((sql, start, end) -> {
                throw handlerError;
            }, () -> {
                assertSame(handlerError, assertThrows(Error.class, () -> op.run(stmt)));
                assertArrayEquals(op.isBatch() ? new Throwable[] { cleanupFailure } : new Throwable[0], handlerError.getSuppressed());
                op.verifyCleanup(stmt);
                verify(rs, times(op == ExecutionOp.QUERY ? 1 : 0)).close();
            });
        }

        @ParameterizedTest
        @EnumSource(ExecutionOp.class)
        void nonErrorCleanupFailuresAfterFailedExecutionAreLoggedExceptTheBatchClearings(final ExecutionOp op) throws Exception {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final SQLException primary = new SQLException("driver execution failed");
            final SQLException cleanupFailure = new SQLException("clear failed");
            final AtomicInteger handled = new AtomicInteger();
            op.stubExecutionFailure(stmt, primary);
            op.stubCleanupFailure(stmt, cleanupFailure);

            withSqlLogHandling((sql, start, end) -> {
                handled.incrementAndGet();
                throw new IllegalStateException("handler runtime failure");
            }, () -> {
                assertSame(primary, assertThrows(SQLException.class, () -> op.run(stmt)));
                assertArrayEquals(op.isBatch() ? new Throwable[] { cleanupFailure } : new Throwable[0], primary.getSuppressed());
                op.verifyCleanup(stmt);
            });

            assertEquals(1, handled.get());
        }

        @ParameterizedTest(name = "handlerFails={0}, sqlLogHandling={1}")
        @MethodSource("executeQueryCleanupFailures")
        void executeQueryClosesResultSetWhenCleanupFailsAfterSuccessfulExecution(final boolean handlerFails, final boolean sqlLogHandling) throws Exception {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet rs = mock(ResultSet.class);
            final AssertionError cleanupError = new AssertionError("cleanup boom");
            when(stmt.executeQuery()).thenReturn(rs);

            if (!handlerFails) {
                doThrow(cleanupError).when(stmt).clearParameters();
            }

            final TriConsumer<String, Long, Long> handler = handlerFails ? (sql, start, end) -> {
                throw cleanupError;
            } : (sql, start, end) -> {
            };

            withSqlLogHandling(sqlLogHandling ? handler : null, () -> {
                assertSame(cleanupError, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(stmt)));
                assertEquals(0, cleanupError.getSuppressed().length);
                verify(stmt).clearParameters();
                verify(rs).close();
            });
        }

        @ParameterizedTest
        @MethodSource("executeQueryCleanupFailures")
        void executeReleasesUndeliveredResultsAndPreservesTheReusableStatement(final boolean handlerFails, final boolean sqlLogHandling) throws Exception {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet rows = mock(ResultSet.class);
            final AssertionError failure = new AssertionError("after execute");
            when(stmt.execute()).thenReturn(true, false);
            when(stmt.getResultSet()).thenReturn(rows);
            when(stmt.getUpdateCount()).thenReturn(-1);
            if (!handlerFails) {
                doThrow(failure).doNothing().when(stmt).clearParameters();
            }

            try (PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false)) {
                withSqlLogHandling(sqlLogHandling ? (sql, start, end) -> {
                    if (handlerFails) {
                        throw failure;
                    }
                } : null, () -> assertSame(failure, assertThrows(AssertionError.class, query::execute)));

                verify(rows).close();
                verify(stmt).getMoreResults();
                verify(stmt, never()).close();
                assertFalse(query.execute());
            }
            verify(stmt).close();
        }

        @Test
        void executeKeepsTheCleanupErrorPrimaryWhenClosingTheCursorFails() throws SQLException {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet rows = mock(ResultSet.class);
            final AssertionError cleanup = new AssertionError("clear");
            final AssertionError close = new AssertionError("cursor");
            when(stmt.execute()).thenReturn(true);
            when(stmt.getResultSet()).thenReturn(rows);
            doThrow(cleanup).when(stmt).clearParameters();
            doThrow(close).when(rows).close();

            assertSame(cleanup, assertThrows(AssertionError.class, () -> JdbcUtil.execute(stmt)));
            assertArrayEquals(new Throwable[] { close }, cleanup.getSuppressed());
            verify(stmt, never()).getMoreResults();
            verify(stmt, never()).close();
        }

        @ParameterizedTest
        @ValueSource(ints = { -1, 0, 7 })
        void executeCleanupRecoversAnUnreadUpdateCountOnAReusableStatement(final int count) throws SQLException {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final AssertionError primary = new AssertionError("clear");
            final SQLException lookup = new SQLException("lookup");
            when(stmt.execute()).thenReturn(false);
            when(stmt.getUpdateCount()).thenThrow(lookup).thenReturn(count, -1);
            doThrow(primary).doNothing().when(stmt).clearParameters();
            try (PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false)) {
                assertSame(primary, assertThrows(AssertionError.class, query::execute));
                assertArrayEquals(new Throwable[] { lookup }, primary.getSuppressed());
                verify(stmt, times(count < 0 ? 2 : 3)).getUpdateCount();
                verify(stmt, times(count < 0 ? 0 : 1)).getMoreResults();
                verify(stmt, never()).close();
                assertFalse(query.execute());
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void executeDoesNotAdvanceAfterTheEndOrADriverFailure(final boolean failedExecution) throws SQLException {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final SQLException execution = new SQLException("execute");
            final AssertionError cleanup = new AssertionError("clear");
            if (failedExecution) {
                when(stmt.execute()).thenThrow(execution);
            } else {
                when(stmt.execute()).thenReturn(false);
                when(stmt.getUpdateCount()).thenReturn(-1);
            }
            doThrow(cleanup).when(stmt).clearParameters();

            try (PreparedQuery query = new PreparedQuery(stmt).closeAfterExecution(false)) {
                if (failedExecution) {
                    assertSame(execution, assertThrows(SQLException.class, query::execute));
                    assertArrayEquals(new Throwable[] { cleanup }, execution.getSuppressed());
                    verify(stmt, never()).getUpdateCount();
                } else {
                    assertSame(cleanup, assertThrows(AssertionError.class, query::execute));
                }
                verify(stmt, never()).getResultSet();
                verify(stmt, never()).getMoreResults();
            }
        }

        @ParameterizedTest(name = "sqlLogHandling={0}")
        @ValueSource(booleans = { true, false })
        void executeQueryKeepsCleanupErrorPrimaryWhenClosingTheResultSetFails(final boolean sqlLogHandling) throws Exception {
            final AssertionError cleanupError = new AssertionError("clear boom");
            final TriConsumer<String, Long, Long> handler = sqlLogHandling ? (sql, start, end) -> {
            } : null;

            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet closeErrorRs = mock(ResultSet.class);
            final AssertionError closeError = new AssertionError("close boom");
            when(stmt.executeQuery()).thenReturn(closeErrorRs);
            doThrow(cleanupError).when(stmt).clearParameters();
            doThrow(closeError).when(closeErrorRs).close();

            withSqlLogHandling(handler, () -> {
                assertSame(cleanupError, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(stmt)));
                assertArrayEquals(new Throwable[] { closeError }, cleanupError.getSuppressed());
            });

            final PreparedStatement stmt2 = mock(PreparedStatement.class);
            final ResultSet interruptedRs = mock(ResultSet.class);
            final AssertionError cleanupError2 = new AssertionError("clear boom");
            when(stmt2.executeQuery()).thenReturn(interruptedRs);
            doThrow(cleanupError2).when(stmt2).clearParameters();
            doAnswer(inv -> {
                throw new InterruptedException("undeclared interrupt from close");
            }).when(interruptedRs).close();

            try {
                withSqlLogHandling(handler, () -> {
                    assertSame(cleanupError2, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(stmt2)));
                    assertEquals(0, cleanupError2.getSuppressed().length);
                    assertTrue(Thread.currentThread().isInterrupted(), "the interrupt reported by the close must not be lost");
                });
            } finally {
                Thread.interrupted();
            }
        }

        @ParameterizedTest(name = "sqlLogHandling={0}")
        @ValueSource(booleans = { true, false })
        void executeQueryReturnsOpenResultSetWhenParameterClearingFailsWithAnException(final boolean sqlLogHandling) throws Exception {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ResultSet rs = mock(ResultSet.class);
            when(stmt.executeQuery()).thenReturn(rs);
            when(rs.getInt(1)).thenReturn(42);
            doThrow(new SQLException("clearParameters failed")).when(stmt).clearParameters();

            withSqlLogHandling(sqlLogHandling ? (sql, start, end) -> {
            } : null, () -> {
                final ResultSet result = JdbcUtil.executeQuery(stmt);
                assertEquals(42, result.getInt(1));
                verify(rs, never()).close();
            });
        }
    }

    // ---- Undeclared Checked Exceptions & Close Errors During Cleanup ----

    @Nested
    class UndeclaredCheckedCleanup {

        @SuppressWarnings("unchecked")
        private static <E extends Throwable> void sneakyThrow(final Throwable e) throws E {
            throw (E) e;
        }

        @Test
        void sqlLogHandlerUndeclaredCheckedFailureKeepsQueryResultAndClearsParameters() throws Exception {
            JdbcUtil.setSqlLogHandler((sql, start, end) -> sneakyThrow(new IOException("handler failure")));

            try (ResultSet result = JdbcUtil.executeQuery(mockPreparedStatement)) {
                assertNotNull(result);
            }

            verify(mockPreparedStatement).clearParameters();
            verify(mockResultSet).close();
        }

        @ParameterizedTest(name = "large={0}")
        @ValueSource(booleans = { false, true })
        void sqlLogHandlerUndeclaredCheckedFailureKeepsBatchFailurePrimaryAndClearsBatch(final boolean large) throws Exception {
            final SQLException primary = new SQLException("batch failed");
            doThrow(primary).when(mockStatement).executeBatch();
            doThrow(primary).when(mockStatement).executeLargeBatch();
            JdbcUtil.setSqlLogHandler((sql, start, end) -> sneakyThrow(new IOException("handler failure")));

            assertSame(primary, assertThrows(SQLException.class, () -> {
                if (large) {
                    JdbcUtil.executeLargeBatch(mockStatement);
                } else {
                    JdbcUtil.executeBatch(mockStatement);
                }
            }));

            verify(mockStatement).clearBatch();
        }

        @Test
        void undeclaredCheckedParameterCleanupFailureKeepsResultAndPrimaryFailure() throws Exception {
            doAnswer(invocation -> {
                throw new IOException("clear failed");
            }).when(mockPreparedStatement).clearParameters();
            when(mockPreparedStatement.executeUpdate()).thenReturn(7);

            assertEquals(7, JdbcUtil.executeUpdate(mockPreparedStatement));

            final SQLException primary = new SQLException("execution failed");
            doThrow(primary).when(mockPreparedStatement).execute();

            assertSame(primary, assertThrows(SQLException.class, () -> JdbcUtil.execute(mockPreparedStatement)));
        }

        @Test
        void closeWithLookupFailureAttachesRawUndeclaredCheckedCloseFailure() throws Exception {
            final SQLException lookupFailure = new SQLException("getStatement failed");
            final IOException closeFailure = new IOException("close failed");
            when(mockResultSet.getStatement()).thenThrow(lookupFailure);
            doAnswer(invocation -> {
                throw closeFailure;
            }).when(mockResultSet).close();

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(mockResultSet, true, false));

            assertSame(lookupFailure, thrown.getCause());
            assertArrayEquals(new Throwable[] { closeFailure }, lookupFailure.getSuppressed());
        }

        @Test
        void closeWithoutLookupFailureStillWrapsUndeclaredCheckedCloseFailure() throws Exception {
            final IOException closeFailure = new IOException("close failed");
            when(mockResultSet.getStatement()).thenReturn(mockStatement);
            doAnswer(invocation -> {
                throw closeFailure;
            }).when(mockResultSet).close();

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.close(mockResultSet, true, false));

            assertSame(closeFailure, thrown.getCause());
            verify(mockStatement).close();
        }

        @SuppressWarnings("deprecation")
        @Test
        void singleResourceCloseWrapsUndeclaredCheckedFailureAsMultiResourceOverloadsDo() throws Exception {
            final IOException rsFailure = new IOException("rs close failed");
            final IOException stmtFailure = new IOException("stmt close failed");
            final IOException connFailure = new IOException("conn close failed");
            doAnswer(invocation -> {
                throw rsFailure;
            }).when(mockResultSet).close();
            doAnswer(invocation -> {
                throw stmtFailure;
            }).when(mockStatement).close();
            doAnswer(invocation -> {
                throw connFailure;
            }).when(mockConnection).close();

            assertSame(rsFailure, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(mockResultSet)).getCause());
            assertSame(stmtFailure, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(mockStatement)).getCause());
            assertSame(connFailure, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(mockConnection)).getCause());
            assertSame(rsFailure, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(mockResultSet, (Statement) null)).getCause());
        }

        @SuppressWarnings("deprecation")
        @Test
        void singleResourceCloseKeepsSqlAndUncheckedFailureMapping() throws Exception {
            final SQLException sqlFailure = new SQLException("close failed");
            final IllegalArgumentException runtimeFailure = new IllegalArgumentException("close failed");
            final LinkageError error = new LinkageError("close failed");
            doThrow(sqlFailure).when(mockResultSet).close();
            doThrow(runtimeFailure).when(mockStatement).close();
            doThrow(error).when(mockConnection).close();

            assertSame(sqlFailure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(mockResultSet)).getCause());
            assertSame(runtimeFailure, assertThrows(IllegalArgumentException.class, () -> JdbcUtil.close(mockStatement)));
            assertSame(error, assertThrows(LinkageError.class, () -> JdbcUtil.close(mockConnection)));
        }

        @SuppressWarnings("deprecation")
        @Test
        void getColumnValueByLabelRejectsNullOrEmptyLabelBeforeReachingTheDriver() {
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnValue(mockResultSet, (String) null));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnValue(mockResultSet, ""));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnValue(mockResultSet, (String) null, String.class));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnValue(mockResultSet, "", String.class));

            verifyNoInteractions(mockResultSet);
        }

        @ParameterizedTest(name = "operation={0}")
        @ValueSource(ints = { 0, 1, 2 })
        void closeErrorDoesNotReplaceExecutionFailure(final int operation) throws Exception {
            final SQLException primary = new SQLException("execution failed");
            final LinkageError closeError = new LinkageError("close failed");
            doThrow(primary).when(mockPreparedStatement).executeQuery();
            doThrow(primary).when(mockPreparedStatement).executeUpdate();
            doThrow(primary).when(mockPreparedStatement).execute();
            doThrow(closeError).when(mockPreparedStatement).close();

            final Throwables.Runnable<SQLException> command = switch (operation) {
                case 0 -> () -> JdbcUtil.executeQuery(mockConnection, "SELECT 1");
                case 1 -> () -> JdbcUtil.executeUpdate(mockConnection, "UPDATE t SET a = 1");
                default -> () -> JdbcUtil.execute(mockConnection, "UPDATE t SET a = 1");
            };

            assertSame(primary, assertThrows(SQLException.class, command::run));
            assertArrayEquals(new Throwable[] { closeError }, primary.getSuppressed());
            verify(mockPreparedStatement).close();
        }

        @ParameterizedTest(name = "variant={0}")
        @ValueSource(ints = { 0, 1, 2, 3 })
        void closeErrorDoesNotReplaceBatchFailure(final int variant) throws Exception {
            final boolean large = variant % 2 == 1;
            final boolean autoCommit = variant >= 2;
            final SQLException primary = new SQLException("batch failed");
            final LinkageError closeError = new LinkageError("close failed");
            when(mockConnection.getAutoCommit()).thenReturn(autoCommit);
            doThrow(primary).when(mockPreparedStatement).executeBatch();
            doThrow(primary).when(mockPreparedStatement).executeLargeBatch();
            doThrow(closeError).when(mockPreparedStatement).close();
            final List<Object[]> rows = List.of(new Object[] { 1 }, new Object[] { 2 });

            assertSame(primary, assertThrows(SQLException.class, () -> {
                if (large) {
                    JdbcUtil.executeLargeBatchUpdate(mockConnection, "UPDATE t SET a = ?", rows, 10);
                } else {
                    JdbcUtil.executeBatchUpdate(mockConnection, "UPDATE t SET a = ?", rows, 10);
                }
            }));
            assertArrayEquals(new Throwable[] { closeError }, primary.getSuppressed());
            verify(mockPreparedStatement).close();

            if (autoCommit) {
                verify(mockConnection).rollback();
                verify(mockConnection).setAutoCommit(true);
            }
        }

        @Test
        void closeErrorStillPropagatesAfterSuccessfulUpdate() throws Exception {
            final LinkageError closeError = new LinkageError("close failed");
            when(mockPreparedStatement.executeUpdate()).thenReturn(1);
            doThrow(closeError).when(mockPreparedStatement).close();

            assertSame(closeError, assertThrows(LinkageError.class, () -> JdbcUtil.executeUpdate(mockConnection, "UPDATE t SET a = 1")));
        }

        @Test
        void closeErrorDoesNotReplaceColumnNameProbeFailure() throws Exception {
            final SQLException primary = new SQLException("metadata failed");
            final LinkageError closeError = new LinkageError("close failed");
            when(mockResultSetMetaData.getColumnCount()).thenThrow(primary);
            doThrow(closeError).when(mockPreparedStatement).close();

            assertSame(primary, assertThrows(SQLException.class, () -> JdbcUtil.getColumnNames(mockConnection, "plain_tbl")));
            assertArrayEquals(new Throwable[] { closeError }, primary.getSuppressed());
            verify(mockConnection).prepareStatement("SELECT * FROM plain_tbl WHERE 1 > 2");
        }

        @Test
        void closeWithLookupFailureAttachesDriverIllegalStateExceptionAsIs() throws Exception {
            final SQLException lookupFailure = new SQLException("getStatement failed");
            final IllegalStateException closeFailure = new IllegalStateException("Unexpected JDBC resource close failure", new IOException("cause"));
            when(mockResultSet.getStatement()).thenThrow(lookupFailure);
            doThrow(closeFailure).when(mockResultSet).close();

            assertSame(lookupFailure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(mockResultSet, true, true)).getCause());
            assertArrayEquals(new Throwable[] { closeFailure }, lookupFailure.getSuppressed());
        }

        @ParameterizedTest
        @ValueSource(strings = { "handler", "extractor", "parameters", "batch" })
        void cleanupRethrowingTheExecutionInterruptionLeavesItForTheCaller(final String site) throws SQLException {
            final InterruptedException failure = new InterruptedException(site);
            final boolean[] cleanupRan = { false };
            final Runnable cleanup = () -> {
                cleanupRan[0] = true;
                sneakyThrow(failure);
            };
            doAnswer(call -> {
                throw failure;
            }).when(mockPreparedStatement).executeUpdate();
            doAnswer(call -> {
                throw failure;
            }).when(mockPreparedStatement).executeBatch();
            switch (site) {
                case "handler" -> JdbcUtil.setSqlLogHandler((sql, start, end) -> cleanup.run());
                case "extractor" -> {
                    JdbcUtil.setSqlLogHandler((sql, start, end) -> {
                    });
                    JdbcUtil.setSqlExtractor(stmt -> {
                        cleanup.run();
                        return null;
                    });
                }
                case "parameters" -> doAnswer(call -> {
                    cleanup.run();
                    return null;
                }).when(mockPreparedStatement).clearParameters();
                case "batch" -> doAnswer(call -> {
                    cleanup.run();
                    return null;
                }).when(mockPreparedStatement).clearBatch();
                default -> throw new AssertionError(site);
            }

            try {
                assertSame(failure, assertThrows(InterruptedException.class, () -> {
                    if ("batch".equals(site)) {
                        JdbcUtil.executeBatch(mockPreparedStatement);
                    } else {
                        JdbcUtil.executeUpdate(mockPreparedStatement);
                    }
                }));
                assertTrue(cleanupRan[0]);
                assertEquals(0, failure.getSuppressed().length);
                assertFalse(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }

        @ParameterizedTest(name = "site={0}")
        @ValueSource(ints = { 0, 1, 2, 3, 4, 5, 6, 7 })
        void swallowedOrWrappedUndeclaredInterruptRestoresInterruptFlag(final int site) throws Exception {
            final InterruptedException interrupt = new InterruptedException("interrupted");
            when(mockPreparedStatement.executeUpdate()).thenReturn(3);
            when(mockStatement.executeBatch()).thenReturn(new int[] { 1 });
            when(mockStatement.executeLargeBatch()).thenReturn(new long[] { 1L });

            try {
                switch (site) {
                    case 0 -> {
                        JdbcUtil.setSqlLogHandler((sql, start, end) -> sneakyThrow(interrupt));
                        assertEquals(3, JdbcUtil.executeUpdate(mockPreparedStatement));
                    }
                    case 1 -> {
                        JdbcUtil.setSqlLogHandler((sql, start, end) -> {
                        });
                        JdbcUtil.setSqlExtractor(stmt -> {
                            sneakyThrow(interrupt);
                            return null;
                        });
                        assertEquals(3, JdbcUtil.executeUpdate(mockPreparedStatement));
                    }
                    case 2 -> {
                        doAnswer(invocation -> {
                            throw interrupt;
                        }).when(mockPreparedStatement).clearParameters();
                        assertEquals(3, JdbcUtil.executeUpdate(mockPreparedStatement));
                    }
                    case 3, 4 -> {
                        doAnswer(invocation -> {
                            throw interrupt;
                        }).when(mockStatement).clearBatch();

                        if (site == 3) {
                            assertArrayEquals(new int[] { 1 }, JdbcUtil.executeBatch(mockStatement));
                        } else {
                            assertArrayEquals(new long[] { 1L }, JdbcUtil.executeLargeBatch(mockStatement));
                        }
                    }
                    case 5 -> {
                        doAnswer(invocation -> {
                            throw interrupt;
                        }).when(mockResultSet).close();
                        JdbcUtil.closeQuietly(mockResultSet);
                    }
                    case 6 -> {
                        when(mockResultSet.getStatement()).thenAnswer(invocation -> {
                            throw interrupt;
                        });
                        JdbcUtil.closeQuietly(mockResultSet, true);
                        verify(mockResultSet).close();
                    }
                    default -> {
                        doAnswer(invocation -> {
                            throw interrupt;
                        }).when(mockResultSet).close();
                        assertSame(interrupt, assertThrows(IllegalStateException.class, () -> JdbcUtil.close(mockResultSet)).getCause());
                    }
                }

                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }

        @ParameterizedTest(name = "large={0}")
        @ValueSource(booleans = { false, true })
        void rawThrowableFromBatchCleanupKeepsBatchOutcome(final boolean large) throws Exception {
            final Throwable raw = new Throwable("raw clear failure");
            doAnswer(invocation -> {
                throw raw;
            }).when(mockStatement).clearBatch();
            when(mockStatement.executeBatch()).thenReturn(new int[] { 2 });
            when(mockStatement.executeLargeBatch()).thenReturn(new long[] { 2L });

            if (large) {
                assertArrayEquals(new long[] { 2L }, JdbcUtil.executeLargeBatch(mockStatement));
            } else {
                assertArrayEquals(new int[] { 2 }, JdbcUtil.executeBatch(mockStatement));
            }

            final SQLException primary = new SQLException("batch failed");
            doThrow(primary).when(mockStatement).executeBatch();
            doThrow(primary).when(mockStatement).executeLargeBatch();

            assertSame(primary, assertThrows(SQLException.class, () -> {
                if (large) {
                    JdbcUtil.executeLargeBatch(mockStatement);
                } else {
                    JdbcUtil.executeBatch(mockStatement);
                }
            }));
            assertArrayEquals(new Throwable[] { raw }, primary.getSuppressed());
        }

        @Test
        void rawThrowableFromParameterCleanupOrSqlLogHandlerKeepsStatementOutcome() throws Exception {
            final Throwable raw = new Throwable("raw failure");
            doAnswer(invocation -> {
                throw raw;
            }).when(mockPreparedStatement).clearParameters();
            JdbcUtil.setSqlLogHandler((sql, start, end) -> sneakyThrow(raw));
            when(mockPreparedStatement.executeUpdate()).thenReturn(4);

            assertEquals(4, JdbcUtil.executeUpdate(mockPreparedStatement));

            final SQLException primary = new SQLException("execution failed");
            doThrow(primary).when(mockPreparedStatement).execute();

            assertSame(primary, assertThrows(SQLException.class, () -> JdbcUtil.execute(mockPreparedStatement)));

            JdbcUtil.setSqlLogHandler((sql, start, end) -> {
            });
            JdbcUtil.setSqlExtractor(stmt -> {
                sneakyThrow(raw);
                return null;
            });

            assertEquals(4, JdbcUtil.executeUpdate(mockPreparedStatement));
        }

        @ParameterizedTest(name = "operation={0}")
        @ValueSource(ints = { 0, 1, 2, 3, 4, 5, 6, 7 })
        void connectionCloseErrorDoesNotReplaceDataSourceOperationFailure(final int operation) throws Exception {
            final SQLException primary = new SQLException("operation failed");
            final Error closeError = operation % 2 == 0 ? new LinkageError("close failed") : new AssertionError("close failed");
            doThrow(primary).when(mockPreparedStatement).executeQuery();
            doThrow(primary).when(mockPreparedStatement).executeUpdate();
            doThrow(primary).when(mockPreparedStatement).execute();
            doThrow(primary).when(mockPreparedStatement).executeBatch();
            doThrow(primary).when(mockPreparedStatement).executeLargeBatch();
            doThrow(closeError).when(mockConnection).close();
            final List<Object[]> oneRow = List.<Object[]> of(new Object[] { 1 });

            if (operation == 5 || operation == 7) {
                when(mockConnection.prepareStatement(anyString())).thenThrow(primary);
                when(mockConnection.prepareStatement(anyString(), anyInt(), anyInt())).thenThrow(primary);
            } else if (operation == 6) {
                when(mockConnection.prepareCall(anyString())).thenThrow(primary);
                when(mockConnection.prepareCall(anyString(), anyInt(), anyInt())).thenThrow(primary);
            }

            final Throwables.Runnable<SQLException> command = switch (operation) {
                case 0 -> () -> JdbcUtil.executeQuery(mockDataSource, "SELECT 1");
                case 1 -> () -> JdbcUtil.executeUpdate(mockDataSource, "UPDATE t SET a = 1");
                case 2 -> () -> JdbcUtil.execute(mockDataSource, "UPDATE t SET a = 1");
                case 3 -> () -> JdbcUtil.executeBatchUpdate(mockDataSource, "UPDATE t SET a = ?", oneRow);
                case 4 -> () -> JdbcUtil.executeLargeBatchUpdate(mockDataSource, "UPDATE t SET a = ?", oneRow);
                case 5 -> () -> JdbcUtil.prepareQuery(mockDataSource, "SELECT 1");
                case 6 -> () -> JdbcUtil.prepareCallableQuery(mockDataSource, "{call p()}");
                default -> () -> JdbcUtil.prepareNamedQuery(mockDataSource, "SELECT * FROM t WHERE a = :a");
            };

            assertSame(primary, assertThrows(SQLException.class, () -> JdbcUtil.runIgnoringSpringTransaction(command)));
            assertArrayEquals(new Throwable[] { closeError }, primary.getSuppressed());
            verify(mockConnection).close();
        }

        @ParameterizedTest(name = "tableExists={0}")
        @ValueSource(booleans = { false, true })
        void connectionCloseErrorDoesNotReplaceDataSourceMetadataFailure(final boolean tableExists) throws Exception {
            final SQLException primary = new SQLException("metadata failed");
            final LinkageError closeError = new LinkageError("close failed");
            when(mockConnection.getMetaData()).thenThrow(primary);
            doThrow(closeError).when(mockConnection).close();

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.runIgnoringSpringTransaction(() -> {
                if (tableExists) {
                    JdbcUtil.tableExists(mockDataSource, "users");
                } else {
                    JdbcUtil.getDBProductInfo(mockDataSource);
                }
            }));

            assertSame(primary, thrown.getCause());
            assertArrayEquals(new Throwable[] { closeError }, thrown.getSuppressed());
            verify(mockConnection).close();
        }

        @Test
        void connectionCloseErrorStillPropagatesAfterSuccessfulDataSourceUpdate() throws Exception {
            final LinkageError closeError = new LinkageError("close failed");
            when(mockPreparedStatement.executeUpdate()).thenReturn(1);
            doThrow(closeError).when(mockConnection).close();

            assertSame(closeError, assertThrows(LinkageError.class,
                    () -> JdbcUtil.runIgnoringSpringTransaction(() -> JdbcUtil.executeUpdate(mockDataSource, "UPDATE t SET a = 1"))));
        }

        @Test
        void closeErrorDoesNotReplaceOutParameterResultSetReadFailure() throws Exception {
            final SQLException primary = new SQLException("read failed");
            final LinkageError closeError = new LinkageError("close failed");
            when(mockCallableStatement.getObject(1)).thenReturn(mockResultSet);
            when(mockResultSet.getMetaData()).thenThrow(primary);
            doThrow(closeError).when(mockResultSet).close();

            assertSame(primary,
                    assertThrows(SQLException.class, () -> JdbcUtil.getOutParameters(mockCallableStatement, List.of(Jdbc.OutParam.of(1, Types.REF_CURSOR)))));
            assertArrayEquals(new Throwable[] { closeError }, primary.getSuppressed());
            verify(mockResultSet).close();
        }

        @ParameterizedTest(name = "variant={0}")
        @ValueSource(ints = { 0, 1, 2, 3 })
        void closeErrorDoesNotReplaceBatchCompletionFailure(final int variant) throws Exception {
            final boolean large = variant % 2 == 1;
            final boolean commitFails = variant >= 2;
            final SQLException primary = new SQLException(commitFails ? "commit failed" : "restore failed");
            final LinkageError closeError = new LinkageError("close failed");
            when(mockConnection.getAutoCommit()).thenReturn(true);
            when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
            when(mockPreparedStatement.executeLargeBatch()).thenReturn(new long[] { 1L, 1L });

            if (commitFails) {
                doThrow(primary).when(mockConnection).commit();
            } else {
                doThrow(primary).when(mockConnection).setAutoCommit(true);
            }

            doThrow(closeError).when(mockPreparedStatement).close();
            final List<Object[]> rows = List.of(new Object[] { 1 }, new Object[] { 2 });

            assertSame(primary, assertThrows(SQLException.class, () -> {
                if (large) {
                    JdbcUtil.executeLargeBatchUpdate(mockConnection, "UPDATE t SET a = ?", rows, 10);
                } else {
                    JdbcUtil.executeBatchUpdate(mockConnection, "UPDATE t SET a = ?", rows, 10);
                }
            }));
            assertArrayEquals(new Throwable[] { closeError }, primary.getSuppressed());
            verify(mockPreparedStatement).close();
            verify(mockConnection).setAutoCommit(true);

            if (commitFails) {
                verify(mockConnection).rollback();
            }
        }

        @Test
        void closeWithLookupFailureAttachesNestedCloseFailures() throws Exception {
            final SQLException lookupFailure = new SQLException("getConnection failed");
            final SQLException rsFailure = new SQLException("rs close failed");
            final IOException stmtFailure = new IOException("stmt close failed");
            when(mockResultSet.getStatement()).thenReturn(mockStatement);
            when(mockStatement.getConnection()).thenThrow(lookupFailure);
            doThrow(rsFailure).when(mockResultSet).close();
            doAnswer(invocation -> {
                throw stmtFailure;
            }).when(mockStatement).close();

            assertSame(lookupFailure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.close(mockResultSet, true, true)).getCause());
            assertArrayEquals(new Throwable[] { rsFailure }, lookupFailure.getSuppressed());
            assertArrayEquals(new Throwable[] { stmtFailure }, rsFailure.getSuppressed());
        }

        @Test
        void executeQuery_closeFailureCoversNullAndNonNullResultBranches() throws Exception {
            // 1. executeQuery(Connection, String): result == null when executeQuery fails and close throws VM error.
            final SQLException queryFailure = new SQLException("query failed");
            final UnknownError vmClose = new UnknownError("vm close");
            when(mockPreparedStatement.executeQuery()).thenThrow(queryFailure);
            doThrow(vmClose).when(mockPreparedStatement).close();
            assertSame(vmClose, assertThrows(UnknownError.class, () -> JdbcUtil.executeQuery(mockConnection, "SELECT 1")));
            assertArrayEquals(new Throwable[] { queryFailure }, vmClose.getSuppressed());

            // 2. executeQuery(Connection, String): result != null when extractData succeeds and stmt.close throws Error.
            final PreparedStatement stmt2 = mock(PreparedStatement.class);
            final ResultSet rs2 = mock(ResultSet.class);
            final java.sql.ResultSetMetaData rsmd2 = mock(java.sql.ResultSetMetaData.class);
            final java.sql.Array arr = mock(java.sql.Array.class);
            final AssertionError closeErr = new AssertionError("close failed after extract");
            when(mockConnection.prepareStatement("SELECT arr FROM t")).thenReturn(stmt2);
            when(stmt2.executeQuery()).thenReturn(rs2);
            when(rs2.getMetaData()).thenReturn(rsmd2);
            when(rsmd2.getColumnCount()).thenReturn(1);
            when(rsmd2.getColumnLabel(1)).thenReturn("arr");
            when(rs2.next()).thenReturn(true, false);
            when(rs2.getObject(1)).thenReturn(arr);
            doThrow(closeErr).when(stmt2).close();

            assertSame(closeErr, assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(mockConnection, "SELECT arr FROM t")));
            verify(arr).free();

            // 3. executeQuery(PreparedStatement): rs == null when executeQuery fails and clearParameters throws VM error.
            final PreparedStatement stmt3 = mock(PreparedStatement.class);
            final SQLException execFail3 = new SQLException("exec failed");
            final UnknownError vmClear3 = new UnknownError("vm clear");
            when(stmt3.executeQuery()).thenThrow(execFail3);
            doThrow(vmClear3).when(stmt3).clearParameters();
            assertSame(vmClear3, assertThrows(UnknownError.class, () -> JdbcUtil.executeQuery(stmt3)));
            assertArrayEquals(new Throwable[] { execFail3 }, vmClear3.getSuppressed());
        }

        @Test
        void execute_reusableCleanupCoversStreamingStatementAndWrapFailure() throws Exception {
            // 1. Reusable MySQL streaming statement: closeUndeliveredResults sees streamsMySqlResults(results) == true.
            final PreparedStatement streamingStmt = mock(PreparedStatement.class);
            final Connection conn = mock(Connection.class);
            final java.sql.DatabaseMetaData md = mock(java.sql.DatabaseMetaData.class);
            final ResultSet rs = mock(ResultSet.class);
            final AssertionError clearErr = new AssertionError("clear failed");
            when(streamingStmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
            when(streamingStmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
            when(streamingStmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
            when(streamingStmt.getConnection()).thenReturn(conn);
            when(conn.getMetaData()).thenReturn(md);
            when(md.getDriverName()).thenReturn("MySQL Connector/J");
            when(streamingStmt.execute()).thenReturn(true);
            when(streamingStmt.getResultSet()).thenReturn(rs);
            when(rs.next()).thenReturn(false);
            when(streamingStmt.getMoreResults()).thenReturn(false);
            when(streamingStmt.getUpdateCount()).thenReturn(-1);
            doThrow(clearErr).when(streamingStmt).clearParameters();

            assertSame(clearErr, assertThrows(AssertionError.class, () -> JdbcUtil.execute(streamingStmt, true)));
            verify(rs).close();

            // 2. executeAndDiscard: wrapStreamingCursor closes raw cursor if ResultSetProxy.wrap throws.
            final PreparedStatement stmt2 = mock(PreparedStatement.class);
            final ResultSet rawRs = mock(ResultSet.class);
            final AssertionError wrapErr = new AssertionError("wrap failed");
            when(stmt2.getFetchSize()).thenReturn(Integer.MIN_VALUE);
            when(stmt2.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
            when(stmt2.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
            when(stmt2.getConnection()).thenReturn(conn);
            when(stmt2.execute()).thenReturn(true);
            when(stmt2.getResultSet()).thenReturn(rawRs);
            try (org.mockito.MockedStatic<ResultSetProxy> proxyMock = org.mockito.Mockito.mockStatic(ResultSetProxy.class)) {
                proxyMock.when(() -> ResultSetProxy.wrap(rawRs, true)).thenThrow(wrapErr);
                assertSame(wrapErr, assertThrows(AssertionError.class, () -> JdbcUtil.executeAndDiscard(stmt2)));
            }
            verify(rawRs).close();
        }

        @Test
        void iterateAllResultSetsAndDiscardRemaining_coverClosedStmtPreviousDelegateAndVmLookupError() throws Exception {
            // 1. Unconsumed iterator whose statement is already closed does not call stmt.getResultSet().
            final Statement closedStmt = mock(Statement.class);
            when(closedStmt.isClosed()).thenReturn(true);
            final var unconsumed = JdbcUtil.iterateAllResultSets(closedStmt, true);
            unconsumed.closeResource();
            verify(closedStmt, never()).getResultSet();

            // 2. discardRemainingResults with VirtualMachineError on first lookup rethrows immediately without retry.
            final Statement vmStmt = mock(Statement.class);
            final UnknownError vmLookup = new UnknownError("vm lookup");
            when(vmStmt.getMoreResults()).thenReturn(true);
            when(vmStmt.getResultSet()).thenThrow(vmLookup);
            assertSame(vmLookup, assertThrows(UnknownError.class, () -> JdbcUtil.discardRemainingResults(vmStmt, true, null)));
            verify(vmStmt, org.mockito.Mockito.times(1)).getResultSet();

            // 3. Streaming iterator where first result is delivered, advance gets false + getUpdateCount throws SQLException,
            // then closeResource passes current == null and previous != null to discardRemainingResults.
            final Statement streamStmt = mock(Statement.class);
            final Connection conn = mock(Connection.class);
            final java.sql.DatabaseMetaData md = mock(java.sql.DatabaseMetaData.class);
            final ResultSet rs1 = mock(ResultSet.class);
            when(streamStmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
            when(streamStmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
            when(streamStmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
            when(streamStmt.getConnection()).thenReturn(conn);
            when(conn.getMetaData()).thenReturn(md);
            when(md.getDriverName()).thenReturn("MySQL Connector/J");
            when(streamStmt.getResultSet()).thenReturn(rs1);
            when(rs1.next()).thenReturn(false);
            when(streamStmt.getMoreResults()).thenReturn(false);
            when(streamStmt.getUpdateCount()).thenThrow(new SQLException("transient count")).thenReturn(-1);

            final var it = JdbcUtil.iterateAllResultSets(streamStmt, true);
            assertTrue(it.hasNext());
            assertNotNull(it.next());
            assertThrows(UncheckedSQLException.class, it::hasNext);
            it.closeResource();
            verify(rs1).close();
        }

        @Test
        void resultCleanup_coversRemainingBranches() throws Exception {
            final JdbcUtil.ResultCleanup cleanup = new JdbcUtil.ResultCleanup(null);
            cleanup.setPrimaryFailure(null);
            final SQLException primary = new SQLException("p");
            cleanup.setPrimaryFailure(primary);

            // protectResult: null, non-ArrayList collection, ArrayList with CELLS, ArrayList with ROWS.
            cleanup.protectResult(null, Jdbc.ResultShape.ROWS);
            cleanup.protectResult(new java.util.LinkedList<>(List.of("a")), Jdbc.ResultShape.ROWS);
            cleanup.protectResult(new java.util.ArrayList<>(List.of("a")), Jdbc.ResultShape.CELLS);
            cleanup.protectResult(new java.util.ArrayList<>(List.of(List.of("a"))), Jdbc.ResultShape.ROWS);

            // retainIfDiscarded and forEachOwnedHandle when discarded == null.
            final java.sql.Array h1 = mock(java.sql.Array.class);
            final java.sql.Array h2 = mock(java.sql.Array.class);
            final java.sql.Array borrowed = mock(java.sql.Array.class);
            cleanup.retainIfDiscarded(h1);
            final List<Object> seen = new java.util.ArrayList<>();
            cleanup.forEachOwnedHandle(true, seen::add);
            assertTrue(seen.isEmpty());

            // Now populate discarded + borrowedHandles and exercise all filter combinations.
            cleanup.discard(h1);
            cleanup.discard(h2);
            cleanup.discard(borrowed);
            cleanup.retainIfDiscarded(h1);
            cleanup.forEachOwnedHandle(false, seen::add);
            assertEquals(3, seen.size());

            seen.clear();
            cleanup.forEachOwnedHandle(true, seen::add);
            assertEquals(List.of(h1), seen);

            cleanup.borrowHandle(borrowed);
            seen.clear();
            cleanup.forEachOwnedHandle(false, seen::add);
            assertEquals(2, seen.size());
            assertFalse(seen.contains(borrowed));

            seen.clear();
            cleanup.forEachOwnedHandle(true, seen::add);
            assertEquals(List.of(h1), seen);

            // finishRead with discarded != null inside a HandleProtection scope that has capture == null.
            final JdbcUtil.ResultCleanup cleanup2 = new JdbcUtil.ResultCleanup(null);
            final java.sql.Array freed = mock(java.sql.Array.class);
            cleanup2.discard(freed);
            final WeakIdentityConcurrentMap<Boolean> protectedHandles = new WeakIdentityConcurrentMap<>();
            protectedHandles.put(h1, Boolean.TRUE);
            try (var scope = JdbcUtil.HandleProtection.enter(protectedHandles)) {
                cleanup2.finishRead(List.of("ok"), null, Jdbc.ResultShape.CELLS, null);
            }
            verify(freed).free();
        }
    }
}
