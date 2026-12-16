package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerThrowingErrorOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * An OutOfMemoryError/StackOverflowError thrown by an appender while a transaction logs a failure, or logs a diagnostic it
 * defers until its cleanup is done, was suppressed under the transaction's ordinary failure (a commit or rollback failure, a
 * leaked scope) and reported as that failure. It propagates instead, with that failure suppressed, once the rollback, the
 * rollback actions and the connection cleanup have run.
 */
@Tag("2025")
class TransactionAppenderVirtualMachineErrorTest {

    private static DataSource dataSource(final Connection conn) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        return ds;
    }

    @Test
    void appenderVirtualMachineErrorOfTheCommitFailureWarningWins() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DataSource ds = dataSource(conn);
        final SQLException commitFailure = new SQLException("commit failed");
        doThrow(commitFailure).when(conn).commit();
        final OutOfMemoryError logError = new OutOfMemoryError("appender");
        final AtomicInteger rollbackActions = new AtomicInteger();

        final SqlTransaction tx = JdbcUtil.beginTransaction(ds);
        tx.context().addRollbackAction(rollbackActions::incrementAndGet);
        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to commit", new AtomicInteger(), () -> logError,
                () -> assertSame(logError, assertThrows(OutOfMemoryError.class, tx::commit)));

        assertEquals(1, logError.getSuppressed().length);
        assertSame(commitFailure, assertInstanceOf(UncheckedSQLException.class, logError.getSuppressed()[0]).getCause());
        assertEquals(1, rollbackActions.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, tx.status());
        verify(conn).rollback();
        verify(conn).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void fatalResetDiagnosticRetainsTheCommitActionAndIsolationFailures(final boolean fatalIsolation) throws SQLException {
        final Connection conn = mock(Connection.class);
        final SqlTransaction tx = JdbcUtil.beginTransaction(dataSource(conn));
        final AssertionError action = new AssertionError("commit action");
        final SQLException reset = new SQLException("auto-commit");
        final StackOverflowError diagnostic = new StackOverflowError("reset warning");
        final Error isolation = fatalIsolation ? new InternalError("isolation") : new AssertionError("isolation");
        tx.context().addCommitAction(null, () -> {
            throw action;
        });
        doThrow(reset).when(conn).setAutoCommit(true);
        doThrow(isolation).when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to reset autoCommit", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(fatalIsolation ? isolation : diagnostic, assertThrows(VirtualMachineError.class, tx::commit)));

        // A fatal driver failure takes priority over a fatal warning. An ordinary reset failure
        // stays on the action that was already propagating when cleanup began.
        if (fatalIsolation) {
            assertEquals(List.of(diagnostic, action), List.of(isolation.getSuppressed()));
            assertEquals(List.of(reset), List.of(diagnostic.getSuppressed()));
            assertEquals(0, action.getSuppressed().length);
        } else {
            assertEquals(List.of(reset, action), List.of(diagnostic.getSuppressed()));
            assertEquals(List.of(isolation), List.of(action.getSuppressed()));
            assertEquals(0, isolation.getSuppressed().length);
        }
        assertEquals(SqlTransaction.Status.COMMITTED, tx.status());
        verify(conn).close();
    }

    @Test
    void runOutsideTransaction_fatalRollbackDiagnosticPropagatesAfterRestoringTheOuterScope() throws SQLException {
        final Connection outerConn = mock(Connection.class);
        final Connection leakedConn = mock(Connection.class);
        final DataSource ds = dataSource(outerConn);
        when(ds.getConnection()).thenReturn(outerConn, leakedConn);
        final IllegalArgumentException commandFailure = new IllegalArgumentException("callback failed");
        final StackOverflowError logError = new StackOverflowError("appender");

        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds)) {
            withLoggerThrowingErrorOn(SqlTransaction.class, "has been rolled back successfully", new AtomicInteger(), () -> logError, () -> {
                final var actual = assertThrows(StackOverflowError.class, () -> outer.runOutsideTransaction(() -> {
                    JdbcUtil.beginTransaction(ds);
                    throw commandFailure;
                }));
                assertSame(logError, actual);
            });
            assertEquals(2, logError.getSuppressed().length);
            assertInstanceOf(IllegalStateException.class, logError.getSuppressed()[0]);
            assertSame(commandFailure, logError.getSuppressed()[1]);
            assertEquals(0, commandFailure.getSuppressed().length);
            assertSame(outer.context(), SqlTransaction.CreatedBy.JDBC_UTIL.current(ds));
            assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
            verify(leakedConn).rollback();
            verify(leakedConn).close();
            outer.commit();
        }
        verify(outerConn).commit();
    }

    @Test
    void appenderVirtualMachineErrorOfTheRollbackFailureWarningWins() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DataSource ds = dataSource(conn);
        final SQLException rollbackFailure = new SQLException("rollback failed");
        doThrow(rollbackFailure).when(conn).rollback();
        final StackOverflowError logError = new StackOverflowError("appender");
        final AtomicInteger rollbackActions = new AtomicInteger();

        final SqlTransaction tx = JdbcUtil.beginTransaction(ds);
        tx.context().addRollbackAction(rollbackActions::incrementAndGet);
        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to roll back transaction", new AtomicInteger(), () -> logError,
                () -> assertSame(logError, assertThrows(StackOverflowError.class, tx::rollback)));

        assertTrue(List.of(logError.getSuppressed()).stream().anyMatch(e -> e instanceof UncheckedSQLException && e.getCause() == rollbackFailure),
                () -> List.of(logError.getSuppressed()).toString());
        assertEquals(1, rollbackActions.get());
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, tx.status());
        verify(conn).close();
    }

    // The warning about the leaked nested scope is deferred until the outermost commit has rolled back and released the
    // connection; it used to be suppressed under the leak failure the commit throws.
    @Test
    void deferredAppenderVirtualMachineErrorOfALeakedScopeWinsOverTheLeakFailure() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DataSource ds = dataSource(conn);
        final OutOfMemoryError logError = new OutOfMemoryError("appender");

        final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
        final SqlTransaction nested = JdbcUtil.beginTransaction(ds);
        assertSame(outer.context(), nested.context());

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", new AtomicInteger(), () -> logError,
                () -> assertSame(logError, assertThrows(OutOfMemoryError.class, outer::commit)));

        assertEquals(1, logError.getSuppressed().length);
        assertInstanceOf(IllegalStateException.class, logError.getSuppressed()[0]);
        assertFalse(List.of(logError.getSuppressed()[0].getSuppressed()).contains(logError));
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
        verify(conn).rollback();
        verify(conn).close();
    }

    // An ordinary appender Error of the same warning stays suppressed under the leak failure.
    @Test
    void deferredOrdinaryAppenderErrorOfALeakedScopeStaysSuppressed() throws SQLException {
        final Connection conn = mock(Connection.class);
        final DataSource ds = dataSource(conn);
        final AssertionError logError = new AssertionError("appender");

        final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
        JdbcUtil.beginTransaction(ds);

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", new AtomicInteger(), () -> logError, () -> {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, outer::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(logError), () -> List.of(thrown.getSuppressed()).toString());
        });
        verify(conn).rollback();
        verify(conn).close();
    }
}
