package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;

class TransactionLogFailureTest extends TestBase {
    private final DataSource source = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final AtomicInteger failures = new AtomicInteger();
    private final AtomicInteger actions = new AtomicInteger();

    @BeforeEach
    void configureConnection() throws SQLException {
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
    }

    @Test
    void failingAppenderCannotStrandScopesOrPreventCommitAndRelease() throws SQLException {
        withLoggerFailingOn(SqlTransaction.class, "", failures, () -> {
            try (SqlTransaction outer = JdbcUtil.beginTransaction(source)) {
                try (SqlTransaction inner = JdbcUtil.beginTransaction(source)) {
                    assertSame(outer.context(), inner.context());
                    inner.commit();
                }
                outer.context().addCommitAction(null, () -> {
                    throw new IllegalStateException("callback");
                });
                outer.context().addCommitAction(null, actions::incrementAndGet);
                outer.commit();
                assertEquals(SqlTransaction.Status.COMMITTED, outer.status());
            }
        });

        assertTrue(failures.get() > 0);
        assertEquals(1, actions.get());
        assertNull(TransactionContext.getTransaction(source, SqlTransaction.CreatedBy.JDBC_UTIL));
        verify(connection).commit();
        verify(connection, never()).rollback();
        verify(connection).setAutoCommit(true);
        verify(connection).close();
    }

    @Test
    void failureAtCommitDoesNotHideTheDriverFailureOrSkipRollback() throws SQLException {
        final SQLException constraintFailure = new SQLException("constraint");
        doThrow(constraintFailure).when(connection).commit();
        final SqlTransaction tx = JdbcUtil.beginTransaction(source);
        tx.context().addRollbackAction(actions::incrementAndGet);
        withLoggerFailingOn(SqlTransaction.class, "Failed to commit", failures, () -> {
            final UncheckedSQLException exception = assertThrows(UncheckedSQLException.class, tx::commit);
            assertSame(constraintFailure, exception.getCause());
        });

        assertTrue(failures.get() > 0);
        assertEquals(1, actions.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, tx.status());
        verify(connection).rollback();
        verify(connection).close();
    }

    @Test
    void warningAboutLeakedScopeCannotInterruptRollback() throws SQLException {
        final SqlTransaction outer = JdbcUtil.beginTransaction(source);
        final SqlTransaction leaked = JdbcUtil.beginTransaction(source);
        leaked.context().addRollbackAction(actions::incrementAndGet);

        withLoggerFailingOn(SqlTransaction.class, "was never completed", failures, () -> assertThrows(RollbackOnlyException.class, outer::commit));

        assertTrue(failures.get() > 0);
        assertTrue(leaked.isCompleted());
        assertEquals(1, actions.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
        assertNull(TransactionContext.getTransaction(source, SqlTransaction.CreatedBy.JDBC_UTIL));
        verify(connection).rollback();
        verify(connection).close();
    }

    @Test
    void failureLoggingCleanupErrorsDoesNotAbandonSubsequentSteps() throws SQLException {
        final SqlTransaction tx = JdbcUtil.beginTransaction(source);
        doThrow(new SQLException("reset")).when(connection).setAutoCommit(true);
        tx.context().addRollbackAction(actions::incrementAndGet);
        tx.context().addRollbackAction(() -> {
            throw new IllegalArgumentException("rollback action");
        });

        withLoggerFailingOn(SqlTransaction.class, "Failed to", failures, tx::rollbackIfNotCommitted);

        assertTrue(failures.get() >= 2);
        assertEquals(1, actions.get());
        verify(connection).rollback();
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        verify(connection).close();
    }
}
