package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * An error while the {@link SQLException} of a failed {@code COMMIT} or {@code ROLLBACK} is wrapped (out of memory, stack
 * overflow) must not skip the rollback, the rollback actions and the release of the connection. An error of the rollback or
 * of a commit action that follows a failed {@code COMMIT} must propagate instead of the ordinary commit failure.
 */
class TransactionContextFailureWrappingErrorTest extends TestBase {

    private final Connection conn = mock(Connection.class);
    private final AtomicInteger rollbackActions = new AtomicInteger();

    private SqlTransaction begin() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        final SqlTransaction tx = JdbcUtil.beginTransaction(ds);
        tx.context().addRollbackAction(rollbackActions::incrementAndGet);
        return tx;
    }

    private static void failingToWrap(final Runnable action) {
        final AtomicInteger wrappers = new AtomicInteger();
        try (var wrapper = mockConstruction(UncheckedSQLException.class, (mock, context) -> {
            wrappers.incrementAndGet();
            throw new OutOfMemoryError("wrapper");
        })) {
            // Mockito can wrap the error of the initializer.
            assertThrows(Throwable.class, action::run);
        }
        assertTrue(wrappers.get() > 0, "the failure was not wrapped");
    }

    @Test
    void failedCommitIsRolledBackAndReleased() throws SQLException {
        final SqlTransaction tx = begin();
        doThrow(new SQLException("commit")).when(conn).commit();

        failingToWrap(tx::commit);

        assertEquals(SqlTransaction.Status.ROLLED_BACK, tx.status());
        assertEquals(1, rollbackActions.get());
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void outOfMemoryErrorOfTheRollbackWinsOverTheFailedCommit() throws SQLException {
        final SqlTransaction tx = begin();
        final SQLException commitFailure = new SQLException("commit");
        final OutOfMemoryError rollbackError = new OutOfMemoryError("rollback");
        doThrow(commitFailure).when(conn).commit();
        doThrow(rollbackError).when(conn).rollback();

        assertSame(rollbackError, assertThrows(OutOfMemoryError.class, tx::commit));

        assertEquals(1, rollbackError.getSuppressed().length);
        assertSame(commitFailure, assertInstanceOf(UncheckedSQLException.class, rollbackError.getSuppressed()[0]).getCause());
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, tx.status());
        assertEquals(1, rollbackActions.get());
        verify(conn).abort(any());
        verify(conn).close();
    }

    @Test
    void outOfMemoryErrorOfACommitActionWinsOverTheFailedCommit() throws SQLException {
        final SqlTransaction tx = begin();
        final SQLException commitFailure = new SQLException("commit");
        final OutOfMemoryError actionError = new OutOfMemoryError("action");
        doThrow(commitFailure).when(conn).commit();
        tx.context().addCommitAction(null, () -> {
            throw actionError;
        });

        assertSame(actionError, assertThrows(OutOfMemoryError.class, tx::commit));

        assertEquals(1, actionError.getSuppressed().length);
        assertSame(commitFailure, assertInstanceOf(UncheckedSQLException.class, actionError.getSuppressed()[0]).getCause());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, tx.status());
        assertEquals(1, rollbackActions.get());
        verify(conn).close();
    }

    @Test
    void failedRollbackIsAbortedAndReleased() throws SQLException {
        final SqlTransaction tx = begin();
        doThrow(new SQLException("rollback")).when(conn).rollback();

        failingToWrap(tx::rollback);

        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, tx.status());
        assertEquals(1, rollbackActions.get());
        verify(conn).abort(any());
        verify(conn).close();
    }
}
