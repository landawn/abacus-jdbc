package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * Failure precedence and interrupt preservation on the Spring paths of {@link JdbcUtil}: a {@link VirtualMachineError} raised
 * while cleaning up after, or reporting, a failure wins over that failure, and an interrupt caught while looking Spring's state
 * up is not lost.
 */
class JdbcUtilSpringFailurePrecedenceTest extends TestBase {

    private static Error vmError(final String kind) {
        return "oom".equals(kind) ? new OutOfMemoryError("cleanup") : new StackOverflowError("cleanup");
    }

    @ParameterizedTest
    @ValueSource(strings = { "oom", "soe" })
    void beginTransaction_vmErrorReleasingTheSpringBindingWinsOverTheBeginFailure(final String kind) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final SQLException readFailure = new SQLException("getAutoCommit");
        when(conn.getAutoCommit()).thenThrow(readFailure);
        final Error fatal = vmError(kind);
        // Bound for synchronization only (not transaction-active): a JdbcUtil transaction of its own borrows its connection
        // through a local binding, which a failed begin releases.
        final ConnectionHolder holder = new ConnectionHolder(conn) {
            @Override
            public void released() {
                throw fatal;
            }
        };

        TransactionSynchronizationManager.bindResource(ds, holder);
        try {
            assertSame(fatal, assertThrows(fatal.getClass(), () -> JdbcUtil.beginTransaction(ds)));

            assertEquals(1, fatal.getSuppressed().length);
            final UncheckedSQLException beginFailure = assertInstanceOf(UncheckedSQLException.class, fatal.getSuppressed()[0]);
            assertSame(readFailure, beginFailure.getCause());
            // The suspended binding is restored, and no transaction was registered.
            assertSame(holder, TransactionSynchronizationManager.getResource(ds));
            assertNull(TransactionContext.getTransaction(ds, SqlTransaction.CreatedBy.JDBC_UTIL));
        } finally {
            TransactionSynchronizationManager.unbindResource(ds);
        }
    }

    @ParameterizedTest
    @CsvSource({ "bound,oom", "bound,soe", "unbound,oom", "unbound,soe" })
    void markRollbackOnly_vmErrorOfTheLoggerWinsOverTheLinkageError(final String method, final String kind) {
        final NoClassDefFoundError linkage = new NoClassDefFoundError("org/springframework/Missing");
        final DataSource ds = proxyFailingWith(linkage);
        final Error fatal = vmError(kind);

        try (MockedStatic<JdbcUtil> util = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
            util.when(() -> JdbcUtil.logSafely(any(Runnable.class))).thenThrow(fatal);

            assertSame(fatal, assertThrows(fatal.getClass(), () -> {
                if ("bound".equals(method)) {
                    JdbcUtil.markSpringTransactionRollbackOnly(ds);
                } else {
                    JdbcUtil.markUnboundSpringTransactionRollbackOnly(ds, new ConnectionHolder(mock(Connection.class), true));
                }
            }));
        }

        assertEquals(List.of(linkage), List.of(fatal.getSuppressed()));
    }

    @Test
    void markRollbackOnly_ordinaryLinkageErrorIsThrownWhenTheLoggerSucceeds() {
        final NoClassDefFoundError linkage = new NoClassDefFoundError("org/springframework/Missing");
        final DataSource ds = proxyFailingWith(linkage);

        assertSame(linkage, assertThrows(NoClassDefFoundError.class, () -> JdbcUtil.markSpringTransactionRollbackOnly(ds)));
        assertSame(linkage,
                assertThrows(NoClassDefFoundError.class, () -> JdbcUtil.markUnboundSpringTransactionRollbackOnly(ds, mock(ConnectionHolder.class))));
    }

    @ParameterizedTest
    @ValueSource(strings = { "springResourceRecordingCompletion", "hasSpringTransactionCompleted", "watchCompletion" })
    void interruptedSpringLookupRestoresTheInterruptFlag(final String lookup) {
        final UncheckedInterruptedException interrupt = new UncheckedInterruptedException(new InterruptedException("lookup"));
        final DataSource ds = proxyFailingWith(interrupt);
        final boolean synchronizing = "watchCompletion".equals(lookup);

        if (synchronizing) {
            TransactionSynchronizationManager.initSynchronization();
        }
        try {
            assertFalse(Thread.currentThread().isInterrupted());

            switch (lookup) {
                case "springResourceRecordingCompletion" -> assertNull(JdbcUtil.springResourceRecordingCompletion(ds));
                case "hasSpringTransactionCompleted" -> {
                    final ConnectionHolder holder = mock(ConnectionHolder.class);
                    when(holder.getConnectionHandle()).thenThrow(interrupt);
                    // The outcome is unknown: the transaction is not taken for completed.
                    assertFalse(JdbcUtil.hasSpringTransactionCompleted(holder));
                }
                default -> JdbcUtil.SpringRollbackActions.watchCompletion(ds);
            }

            // The lookup swallowed the interrupt (it can't be reported there): the thread's flag carries it on.
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            if (synchronizing) {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }
    }

    /** A transaction-aware proxy whose target can't be resolved: unwrapping it, as every Spring lookup does first, throws. */
    private static DataSource proxyFailingWith(final RuntimeException failure) {
        return new TransactionAwareDataSourceProxy() {
            @Override
            public DataSource getTargetDataSource() {
                throw failure;
            }
        };
    }

    private static DataSource proxyFailingWith(final Error failure) {
        return new TransactionAwareDataSourceProxy() {
            @Override
            public DataSource getTargetDataSource() {
                throw failure;
            }
        };
    }
}
