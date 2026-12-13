package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;

/**
 * Transaction completion paths facing a checked exception that a driver or wrapper throws without declaring it (Kotlin, a
 * sneaky throw).
 */
public class SqlTransactionUndeclaredCheckedCleanupTest extends TestBase {

    @Mock
    private DataSource dataSource;

    @Mock
    private Connection connection;

    private AutoCloseable mocks;

    @BeforeEach
    public void setUp() throws SQLException {
        mocks = MockitoAnnotations.openMocks(this);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
    }

    @AfterEach
    public void tearDown() throws Exception {
        Thread.interrupted(); // a test that checks the interrupt flag must not leave it set for the next one
        mocks.close();
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(final Throwable e) throws E {
        throw (E) e;
    }

    // ---- rollback actions (an ID setter written in Kotlin, through @AccessFieldByMethod, or a sneaky throw)

    // The rollback actions ran in executeRollback's finally block, through a catch of RuntimeException | Error only: an
    // undeclared checked exception of one escaped there, skipping the older actions and the connection cleanup (the
    // connection was never reset nor released). Like any other exception of an action after a successful rollback, it is
    // now logged only.
    @Test
    void undeclaredCheckedRollbackActionFailureIsLoggedAndTheOtherActionsAndTheCleanupStillRun() throws Exception {
        final List<String> ran = new ArrayList<>();
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        transaction.context().addRollbackAction(() -> ran.add("older"));
        transaction.context().addRollbackAction(() -> sneakyThrow(new IOException("ID setter failed")));

        assertDoesNotThrow(transaction::rollbackIfNotCommitted);

        assertEquals(List.of("older"), ran);
        assertEquals(SqlTransaction.Status.ROLLED_BACK, transaction.status());
        verify(connection).rollback();
        verify(connection).setAutoCommit(true);
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    // After a failed ROLLBACK, the action's undeclared checked exception escaped the finally block in place of the rollback's
    // failure, and the connection was neither aborted nor released.
    @Test
    void undeclaredCheckedRollbackActionFailureIsAttachedToAFailedRollback() throws Exception {
        final List<String> ran = new ArrayList<>();
        final IOException actionFailure = new IOException("ID setter failed");
        final SQLException rollbackFailure = new SQLException("rollback failed");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        transaction.context().addRollbackAction(() -> ran.add("older"));
        transaction.context().addRollbackAction(() -> sneakyThrow(actionFailure));
        doThrow(rollbackFailure).when(connection).rollback();

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, transaction::rollbackIfNotCommitted);

        assertSame(rollbackFailure, thrown.getCause());
        assertArrayEquals(new Throwable[] { actionFailure }, thrown.getSuppressed());
        assertEquals(List.of("older"), ran);
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, transaction.status());
        verify(connection).abort(any(Executor.class));
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    // A nested scope's rollback runs the actions right away (the transaction can only end rolled back): the undeclared
    // checked exception escaped from rollbackIfNotCommitted() of the nested scope, skipping the older actions.
    @Test
    void undeclaredCheckedRollbackActionFailureOfANestedRollbackIsLoggedAndTheOtherActionsRun() throws Exception {
        final List<String> ran = new ArrayList<>();
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);

        try {
            final SqlTransaction nested = JdbcUtil.beginTransaction(dataSource);
            nested.context().addRollbackAction(() -> ran.add("older"));
            nested.context().addRollbackAction(() -> sneakyThrow(new IOException("ID setter failed")));

            assertDoesNotThrow(nested::rollbackIfNotCommitted);

            assertEquals(List.of("older"), ran);
            assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
        } finally {
            outer.rollbackIfNotCommitted();
        }

        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
        verify(connection).close();
    }

    @Test
    void interruptedRollbackActionResetsTheInterruptFlag() throws Exception {
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        transaction.context().addRollbackAction(() -> sneakyThrow(new InterruptedException("interrupted")));

        assertDoesNotThrow(transaction::rollbackIfNotCommitted);

        assertTrue(Thread.interrupted(), "the interrupt reported by the action must not be lost");
        verify(connection).close();
    }

    // ---- commit actions

    @Test
    void undeclaredCheckedCommitActionFailureIsLoggedAndTheLaterActionsAndTheCleanupStillRun() throws Exception {
        final List<String> ran = new ArrayList<>();
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        transaction.context().addCommitAction(null, () -> sneakyThrow(new IOException("invalidation failed")));
        transaction.context().addCommitAction(null, () -> ran.add("later"));

        assertDoesNotThrow(transaction::commit);

        assertEquals(List.of("later"), ran);
        assertEquals(SqlTransaction.Status.COMMITTED, transaction.status());
        verify(connection).setAutoCommit(true);
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    // A commit action's InterruptedException was logged with the interrupt flag left cleared.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void interruptedCommitActionResetsTheInterruptFlag(final boolean wrapped) throws Exception {
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        final InterruptedException interrupt = new InterruptedException("interrupted");
        transaction.context().addCommitAction(null, () -> sneakyThrow(wrapped ? new UncheckedInterruptedException(interrupt) : interrupt));

        assertDoesNotThrow(transaction::commit);

        assertTrue(Thread.interrupted(), "the interrupt reported by the action must not be lost");
        assertEquals(SqlTransaction.Status.COMMITTED, transaction.status());
        verify(connection).close();
    }

    // ---- beginning a transaction or a scope

    @Test
    void undeclaredCheckedAutoCommitFailureInBeginTransactionRestoresAndReleasesTheConnection() throws Exception {
        final IOException failure = new IOException("setAutoCommit failed");
        doAnswer(invocation -> {
            throw failure;
        }).when(connection).setAutoCommit(false);

        assertSame(failure, assertThrows(Exception.class, () -> JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE)));

        verify(connection).setAutoCommit(true); // attempted, so restored
        verify(connection, never()).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    @Test
    void undeclaredCheckedIsolationFailureInBeginTransactionRestoresBothSettingsAndReleasesTheConnection() throws Exception {
        final IOException failure = new IOException("setTransactionIsolation failed");
        doAnswer(invocation -> {
            throw failure;
        }).when(connection).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);

        assertSame(failure, assertThrows(Exception.class, () -> JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE)));

        verify(connection).setAutoCommit(true);
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    @Test
    void undeclaredCheckedIsolationFailureEnteringANestedScopeRestoresTheLevelAndOpensNoScope() throws Exception {
        final IOException failure = new IOException("setTransactionIsolation failed");
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);

        try {
            doAnswer(invocation -> {
                throw failure;
            }).when(connection).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);

            assertSame(failure, assertThrows(Exception.class, () -> JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE)));

            verify(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED); // restored
            assertEquals(1, outer.context().depth());
            assertEquals(IsolationLevel.READ_COMMITTED, outer.context().isolationLevel());
            assertEquals(SqlTransaction.Status.ACTIVE, outer.status());

            outer.commit();
        } finally {
            outer.rollbackIfNotCommitted();
        }

        assertEquals(SqlTransaction.Status.COMMITTED, outer.status());
        verify(connection).commit();
        verify(connection).close();
    }

    // ---- completing a scope

    // A nested commit() whose isolation restore fails keeps the scope open for its cleanup call, and rethrows the failure as
    // it is: an undeclared checked exception was neither wrapped nor replaced.
    @Test
    void undeclaredCheckedIsolationRestoreFailureOfANestedCommitKeepsTheScopeOpen() throws Exception {
        final IOException restoreFailure = new IOException("setTransactionIsolation failed");
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);

        try {
            final SqlTransaction nested = JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE);
            doAnswer(invocation -> {
                throw restoreFailure;
            }).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

            assertSame(restoreFailure, assertThrows(Exception.class, nested::commit));

            assertEquals(2, outer.context().depth());
            assertEquals(SqlTransaction.Status.ACTIVE, outer.status());
            assertFalse(nested.isCompleted());

            nested.rollbackIfNotCommitted(); // completes it: the restore succeeds now

            assertTrue(nested.isCompleted());
            assertEquals(1, outer.context().depth());
            assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
            assertThrows(RollbackOnlyException.class, outer::commit);
        } finally {
            outer.rollbackIfNotCommitted();
        }

        verify(connection, never()).commit();
        verify(connection).rollback();
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    // An undeclared checked exception of the database COMMIT: the transaction is rolled back, the commit actions run (the
    // database may have committed), the connection is released, and the original failure is thrown as it is.
    @Test
    void undeclaredCheckedCommitFailureRollsBackReleasesAndIsThrownAsIs() throws Exception {
        final IOException commitFailure = new IOException("commit failed");
        final List<String> ran = new ArrayList<>();
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        transaction.context().addCommitAction(null, () -> ran.add("commit action"));
        doAnswer(invocation -> {
            throw commitFailure;
        }).when(connection).commit();

        assertSame(commitFailure, assertThrows(Exception.class, transaction::commit));

        assertEquals(0, commitFailure.getSuppressed().length);
        assertEquals(List.of("commit action"), ran);
        assertEquals(SqlTransaction.Status.ROLLED_BACK, transaction.status());
        verify(connection).rollback();
        verify(connection).setAutoCommit(true);
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    // An undeclared checked exception of the database ROLLBACK: FAILED_ROLLBACK, the connection aborted and released without
    // restoring its settings (which would commit the pending work on a pool that restores auto-commit).
    @Test
    void undeclaredCheckedRollbackFailureAbortsAndReleasesTheConnection() throws Exception {
        final IOException rollbackFailure = new IOException("rollback failed");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        doAnswer(invocation -> {
            throw rollbackFailure;
        }).when(connection).rollback();

        assertSame(rollbackFailure, assertThrows(Exception.class, transaction::rollbackIfNotCommitted));

        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, transaction.status());
        verify(connection).abort(any(Executor.class));
        verify(connection, never()).setAutoCommit(true);
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    @Test
    void undeclaredCheckedAbortFailureIsLoggedAndTheConnectionIsStillReleased() throws Exception {
        final SQLException rollbackFailure = new SQLException("rollback failed");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        doThrow(rollbackFailure).when(connection).rollback();
        doAnswer(invocation -> {
            throw new IOException("abort failed");
        }).when(connection).abort(any(Executor.class));

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, transaction::rollbackIfNotCommitted);

        assertSame(rollbackFailure, thrown.getCause());
        assertEquals(0, thrown.getSuppressed().length);
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, transaction.status());
        verify(connection).close();
    }

    // The abort's InterruptedException was logged with the interrupt flag left cleared.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void interruptedAbortResetsTheInterruptFlag(final boolean wrapped) throws Exception {
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        doThrow(new SQLException("rollback failed")).when(connection).rollback();
        doAnswer(invocation -> {
            final InterruptedException interrupt = new InterruptedException("interrupted");
            throw wrapped ? new UncheckedInterruptedException(interrupt) : interrupt;
        }).when(connection).abort(any(Executor.class));

        assertThrows(UncheckedSQLException.class, transaction::rollbackIfNotCommitted);

        assertTrue(Thread.interrupted(), "the interrupt reported by the abort must not be lost");
        verify(connection).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void interruptedRollbackOfLeakedTransactionPreservesTheInterrupt(final boolean wrapped) throws Exception {
        final InterruptedException interrupt = new InterruptedException("interrupted");
        final Exception failure = wrapped ? new UncheckedInterruptedException(interrupt) : interrupt;
        doAnswer(invocation -> {
            throw failure;
        }).when(connection).rollback();
        final IllegalStateException leak = assertThrows(IllegalStateException.class, () -> JdbcUtil.runOutsideTransaction(dataSource, () -> {
            JdbcUtil.beginTransaction(dataSource);
        }));
        assertArrayEquals(new Throwable[] { failure }, leak.getSuppressed());
        assertTrue(Thread.interrupted());
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    @Test
    void repeatedCommandFailureDuringLeakedRollbackDoesNotFormASuppressionCycle() throws Exception {
        final IllegalStateException failure = new IllegalStateException("command and rollback");
        doThrow(failure).when(connection).rollback();
        assertSame(failure, assertThrows(IllegalStateException.class, () -> JdbcUtil.runOutsideTransaction(dataSource, () -> {
            JdbcUtil.beginTransaction(dataSource);
            throw failure;
        })));
        assertEquals(1, failure.getSuppressed().length);
        final IllegalStateException leak = assertInstanceOf(IllegalStateException.class, failure.getSuppressed()[0]);
        assertTrue(leak.getMessage().endsWith("it could not be rolled back"));
        assertEquals(0, leak.getSuppressed().length);
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    // The cleanup after a failed rollback was a try/finally chain: an Error of the abort was replaced by a failure of the
    // release, which also skipped taking the aborted connection from Spring. Every step is attempted now, the first failure
    // propagating with the later ones attached, as in the cleanup after a successful completion.
    @Test
    void failedRollbackCleanupKeepsTheAbortErrorPrimaryOverAReleaseFailure() throws Exception {
        final AssertionError abortError = new AssertionError("abort failed");
        final AssertionError releaseError = new AssertionError("release failed");
        final SQLException rollbackFailure = new SQLException("rollback failed");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        assertTrue(JdbcUtil.isSpringTransactionalUsed(dataSource), "the connection is acquired through Spring here");
        doThrow(rollbackFailure).when(connection).rollback();
        doThrow(abortError).when(connection).abort(any(Executor.class));

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.releaseSpringManagedConnection(any(Connection.class), any(DataSource.class))).thenThrow(releaseError);

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, transaction::rollbackIfNotCommitted);

            assertSame(rollbackFailure, thrown.getCause());
            assertArrayEquals(new Throwable[] { abortError }, thrown.getSuppressed());
            assertArrayEquals(new Throwable[] { releaseError }, abortError.getSuppressed());
            jdbcUtil.verify(() -> JdbcUtil.detachAbortedSpringConnection(connection, dataSource));
        }

        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, transaction.status());
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    @Test
    void failedRollbackCleanupStillDetachesFromSpringWhenTheReleaseFails() throws Exception {
        final AssertionError releaseError = new AssertionError("release failed");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        doThrow(new SQLException("rollback failed")).when(connection).rollback();

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.releaseSpringManagedConnection(any(Connection.class), any(DataSource.class))).thenThrow(releaseError);

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, transaction::rollbackIfNotCommitted);

            assertArrayEquals(new Throwable[] { releaseError }, thrown.getSuppressed());
            jdbcUtil.verify(() -> JdbcUtil.detachAbortedSpringConnection(connection, dataSource), times(1));
        }

        verify(connection).abort(any(Executor.class));
    }

    // ---- scopes left open inside the completing one (no commit() or cleanup call)

    // Exiting a leaked scope restores the isolation level; its undeclared checked failure is thrown after the outermost scope
    // has rolled back and released the connection (by commit(), with the reason the commit failed attached).
    @ParameterizedTest(name = "commit={0}")
    @ValueSource(booleans = { true, false })
    void undeclaredCheckedFailureExitingALeakedScopeIsThrownAfterTheRollback(final boolean commit) throws Exception {
        final IOException restoreFailure = new IOException("setTransactionIsolation failed");
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        final SqlTransaction leaked = JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE);
        doAnswer(invocation -> {
            throw restoreFailure;
        }).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

        assertSame(restoreFailure, assertThrows(Exception.class, commit ? outer::commit : outer::rollbackIfNotCommitted));

        if (commit) {
            assertEquals(1, restoreFailure.getSuppressed().length);
            assertInstanceOf(RollbackOnlyException.class, restoreFailure.getSuppressed()[0]);
        } else {
            assertEquals(0, restoreFailure.getSuppressed().length);
        }

        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
        assertTrue(leaked.isCompleted());
        assertDoesNotThrow(outer::rollbackIfNotCommitted); // completed: a no-op
        verify(connection, never()).commit();
        verify(connection).rollback();
        verify(connection).setAutoCommit(true);
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    // The connection cleanup caught SQLException and RuntimeException | Error only: an undeclared checked exception from
    // restoring auto-commit escaped at once, skipping the isolation reset and the release, which leaked the connection.
    @ParameterizedTest(name = "commit={0}")
    @ValueSource(booleans = { true, false })
    void undeclaredCheckedAutoCommitResetFailureStillResetsIsolationAndReleasesConnection(final boolean commit) throws Exception {
        final IOException resetFailure = new IOException("setAutoCommit failed");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        doAnswer(invocation -> {
            throw resetFailure;
        }).when(connection).setAutoCommit(true);

        final Exception thrown = assertThrows(Exception.class, commit ? transaction::commit : transaction::rollbackIfNotCommitted);

        assertSame(resetFailure, thrown);
        assertEquals(commit ? SqlTransaction.Status.COMMITTED : SqlTransaction.Status.ROLLED_BACK, transaction.status());
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    @Test
    void laterCleanupFailuresAreAttachedToTheFirstUndeclaredCheckedOne() throws Exception {
        final IOException resetFailure = new IOException("setAutoCommit failed");
        final IllegalStateException isolationFailure = new IllegalStateException("setTransactionIsolation failed");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        doAnswer(invocation -> {
            throw resetFailure;
        }).when(connection).setAutoCommit(true);
        doAnswer(invocation -> {
            throw isolationFailure;
        }).when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

        assertSame(resetFailure, assertThrows(Exception.class, transaction::commit));
        assertArrayEquals(new Throwable[] { isolationFailure }, resetFailure.getSuppressed());
        verify(connection).close();
    }

    // Exiting a nested scope that changed the isolation level restores the enclosing one. A forced exit (rollbackIfNotCommitted)
    // caught SQLException | RuntimeException | Error only: an undeclared checked failure left the scope uncompleted and the
    // transaction ACTIVE, so its outermost commit committed the work of the rolled-back scope.
    @Test
    void undeclaredCheckedIsolationRestoreFailureStillExitsNestedScopeAndMarksRollbackOnly() throws Exception {
        final IOException restoreFailure = new IOException("setTransactionIsolation failed");
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);

        try {
            final SqlTransaction nested = JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE);
            doAnswer(invocation -> {
                throw restoreFailure;
            }).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

            assertSame(restoreFailure, assertThrows(Exception.class, nested::rollbackIfNotCommitted));

            assertDoesNotThrow(nested::rollbackIfNotCommitted); // completed: a no-op
            assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
            assertThrows(RollbackOnlyException.class, outer::commit);
            verify(connection, org.mockito.Mockito.never()).commit();
        } finally {
            outer.rollbackIfNotCommitted();
        }

        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    // ---- an undeclared InterruptedException that is attached to another failure instead of propagating

    // BUG FIX: the automatic rollback after a failed commit attached an undeclared InterruptedException of the ROLLBACK to the
    // commit's failure (and logged it) with the interrupt flag left cleared: the thread's interrupt request was lost.
    @Test
    void interruptedRollbackAfterAFailedCommitResetsTheInterruptFlag() throws Exception {
        final SQLException commitFailure = new SQLException("commit failed");
        final InterruptedException interrupt = new InterruptedException("interrupted");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        doThrow(commitFailure).when(connection).commit();
        doAnswer(invocation -> {
            throw interrupt;
        }).when(connection).rollback();

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, transaction::commit);

        assertTrue(Thread.interrupted(), "the interrupt reported by the rollback must not be lost");
        assertSame(commitFailure, thrown.getCause());
        assertArrayEquals(new Throwable[] { interrupt }, thrown.getSuppressed());
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, transaction.status());
        verify(connection).abort(any(Executor.class));
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    // BUG FIX: as above for the connection cleanup after the automatic rollback succeeded: an undeclared
    // InterruptedException from restoring auto-commit was attached to the commit's failure with the flag left cleared.
    @Test
    void interruptedAutoCommitResetAfterAFailedCommitResetsTheInterruptFlag() throws Exception {
        final SQLException commitFailure = new SQLException("commit failed");
        final InterruptedException interrupt = new InterruptedException("interrupted");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        doThrow(commitFailure).when(connection).commit();
        doAnswer(invocation -> {
            throw interrupt;
        }).when(connection).setAutoCommit(true);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, transaction::commit);

        assertTrue(Thread.interrupted(), "the interrupt reported by the auto-commit reset must not be lost");
        assertSame(commitFailure, thrown.getCause());
        assertArrayEquals(new Throwable[] { interrupt }, thrown.getSuppressed());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, transaction.status());
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    @Test
    void interruptedIsolationResetAfterAFailedCommitResetsTheInterruptFlag() throws Exception {
        final SQLException commitFailure = new SQLException("commit failed");
        final InterruptedException interrupt = new InterruptedException("interrupted");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        doThrow(commitFailure).when(connection).commit();
        doAnswer(invocation -> {
            throw interrupt;
        }).when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, transaction::commit);

        assertTrue(Thread.interrupted(), "the interrupt reported by the isolation reset must not be lost");
        assertArrayEquals(new Throwable[] { interrupt }, thrown.getSuppressed());
        verify(connection).close();
    }

    // A later cleanup step's InterruptedException attached to the failure of an earlier step (which propagates).
    @Test
    void interruptedIsolationResetAttachedToAnEarlierCleanupFailureResetsTheInterruptFlag() throws Exception {
        final IOException resetFailure = new IOException("setAutoCommit failed");
        final InterruptedException interrupt = new InterruptedException("interrupted");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        doAnswer(invocation -> {
            throw resetFailure;
        }).when(connection).setAutoCommit(true);
        doAnswer(invocation -> {
            throw interrupt;
        }).when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

        assertSame(resetFailure, assertThrows(Exception.class, transaction::commit));

        assertTrue(Thread.interrupted(), "the interrupt reported by the isolation reset must not be lost");
        assertArrayEquals(new Throwable[] { interrupt }, resetFailure.getSuppressed());
        assertEquals(SqlTransaction.Status.COMMITTED, transaction.status());
        verify(connection).close();
    }

    // The cleanup's InterruptedException attached to the Error of a rollback action, which propagates after the cleanup.
    @Test
    void interruptedCleanupAttachedToARollbackActionErrorResetsTheInterruptFlag() throws Exception {
        final AssertionError actionError = new AssertionError("rollback action failed");
        final InterruptedException interrupt = new InterruptedException("interrupted");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        transaction.context().addRollbackAction(() -> {
            throw actionError;
        });
        doAnswer(invocation -> {
            throw interrupt;
        }).when(connection).setAutoCommit(true);

        assertSame(actionError, assertThrows(AssertionError.class, transaction::rollbackIfNotCommitted));

        assertTrue(Thread.interrupted(), "the interrupt reported by the auto-commit reset must not be lost");
        assertArrayEquals(new Throwable[] { interrupt }, actionError.getSuppressed());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, transaction.status());
        verify(connection).close();
    }

    // Beginning a transaction: the InterruptedException of restoring auto-commit, attached to the failure of the isolation change.
    @Test
    void interruptedAutoCommitRestoreInBeginTransactionResetsTheInterruptFlag() throws Exception {
        final IOException failure = new IOException("setTransactionIsolation failed");
        final InterruptedException interrupt = new InterruptedException("interrupted");
        doAnswer(invocation -> {
            throw failure;
        }).when(connection).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        doAnswer(invocation -> {
            throw interrupt;
        }).when(connection).setAutoCommit(true);

        assertSame(failure, assertThrows(Exception.class, () -> JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE)));

        assertTrue(Thread.interrupted(), "the interrupt reported by the auto-commit restore must not be lost");
        assertArrayEquals(new Throwable[] { interrupt }, failure.getSuppressed());
        verify(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    // Exiting a leaked scope fails first; the InterruptedException of the outermost rollback is attached to that failure.
    @Test
    void interruptedRollbackAttachedToALeakedScopeExitFailureResetsTheInterruptFlag() throws Exception {
        final IOException restoreFailure = new IOException("setTransactionIsolation failed");
        final InterruptedException interrupt = new InterruptedException("interrupted");
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
        JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE); // left open
        doAnswer(invocation -> {
            throw restoreFailure;
        }).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        doAnswer(invocation -> {
            throw interrupt;
        }).when(connection).rollback();

        assertSame(restoreFailure, assertThrows(Exception.class, outer::rollbackIfNotCommitted));

        assertTrue(Thread.interrupted(), "the interrupt reported by the rollback must not be lost");
        assertArrayEquals(new Throwable[] { interrupt }, restoreFailure.getSuppressed());
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, outer.status());
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    /** Where a failure of restoring the connection (or of the cleanup) is attached to another failure that propagates. */
    enum SuppressedInterruptSite {
        /** A nested scope's isolation change fails with an SQLException; restoring the enclosing level is interrupted. */
        ENTER_SCOPE_SQL_FAILURE,
        /** As above, the isolation change failing with an undeclared checked exception. */
        ENTER_SCOPE_UNDECLARED_FAILURE,
        /** A nested commit() can't restore the enclosing level; restoring the nested scope's level back is interrupted. */
        NESTED_COMMIT_EXIT,
        /** Exiting a scope left open inside a committing nested scope is interrupted; the nested scope's exit then fails. */
        COMMIT_EXIT_AFTER_INTERRUPTED_LEAKED_SCOPE_EXIT,
        /** Two scopes left open inside the outermost one: exiting the first fails, exiting the second is interrupted. */
        TWO_FAILING_LEAKED_SCOPE_EXITS,
        /** A participating transaction can't mark the Spring transaction rollback-only; releasing the connection is interrupted. */
        SPRING_MARK_FAILURE_CLEANUP
    }

    /** The failure a scenario threw, and whether the interrupt flag was set right after it (the flag is cleared). */
    private record Outcome(Throwable thrown, boolean interrupted) {
    }

    private static Outcome outcomeOf(final Throwable thrown) {
        return new Outcome(thrown, Thread.interrupted());
    }

    // The interrupt flag is re-set for an undeclared InterruptedException that a scope's entry or exit, or the cleanup of a
    // participating transaction, attaches to the failure that propagates (TransactionContext's addSuppressed), at every site.
    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(SuppressedInterruptSite.class)
    void interruptedExceptionAttachedToAnotherFailureResetsTheInterruptFlag(final SuppressedInterruptSite site) throws Exception {
        final InterruptedException interrupt = new InterruptedException("interrupted");

        final Outcome outcome = switch (site) {
            case ENTER_SCOPE_SQL_FAILURE -> enterScopeWithInterruptedRestore(true, interrupt);
            case ENTER_SCOPE_UNDECLARED_FAILURE -> enterScopeWithInterruptedRestore(false, interrupt);
            case NESTED_COMMIT_EXIT -> nestedCommitWithInterruptedRestore(interrupt);
            case COMMIT_EXIT_AFTER_INTERRUPTED_LEAKED_SCOPE_EXIT -> nestedCommitAfterInterruptedLeakedScopeExit(interrupt);
            case TWO_FAILING_LEAKED_SCOPE_EXITS -> rollbackWithTwoFailingLeakedScopeExits(interrupt);
            case SPRING_MARK_FAILURE_CLEANUP -> participatingRollbackWithInterruptedRelease(interrupt);
        };

        assertTrue(outcome.interrupted(), "the interrupt reported by the suppressed failure must not be lost");
        assertEquals(1, java.util.Arrays.stream(outcome.thrown().getSuppressed()).filter(e -> e == interrupt).count(),
                () -> java.util.Arrays.toString(outcome.thrown().getSuppressed()));
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }

    // enterScope -> restoreIsolationLevel: the failure of the nested isolation change propagates (an SQLException wrapped).
    private Outcome enterScopeWithInterruptedRestore(final boolean sqlFailure, final InterruptedException interrupt) throws Exception {
        final Exception isolationFailure = sqlFailure ? new SQLException("setTransactionIsolation failed") : new IOException("setTransactionIsolation failed");
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);

        try {
            doAnswer(invocation -> {
                throw isolationFailure;
            }).when(connection).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            doAnswer(invocation -> {
                throw interrupt;
            }).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

            final Outcome outcome = outcomeOf(assertThrows(Exception.class, () -> JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE)));

            if (sqlFailure) {
                assertInstanceOf(UncheckedSQLException.class, outcome.thrown());
                assertSame(isolationFailure, outcome.thrown().getCause());
            } else {
                assertSame(isolationFailure, outcome.thrown());
            }

            assertEquals(1, outer.context().depth());
            return outcome;
        } finally {
            outer.rollbackIfNotCommitted();
        }
    }

    // A non-forced exitScope (nested commit()) -> restoreIsolationLevel: the failure to restore the enclosing level propagates.
    private Outcome nestedCommitWithInterruptedRestore(final InterruptedException interrupt) throws Exception {
        final SQLException exitFailure = new SQLException("restoring READ_COMMITTED failed");
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);

        try {
            final SqlTransaction nested = JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE);
            doThrow(exitFailure).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            doAnswer(invocation -> {
                throw interrupt;
            }).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);

            final Outcome outcome = outcomeOf(assertThrows(UncheckedSQLException.class, nested::commit));

            assertSame(exitFailure, outcome.thrown().getCause());
            assertFalse(nested.isCompleted()); // left open for its cleanup call
            nested.rollbackIfNotCommitted();
            return outcome;
        } finally {
            outer.rollbackIfNotCommitted();
        }
    }

    // exitScopeAfterLeaks: the forced exit of the scope left open inside the committing one fails with the InterruptedException;
    // the committing scope's own exit then fails, and the leaked scope's failure is attached to it.
    private Outcome nestedCommitAfterInterruptedLeakedScopeExit(final InterruptedException interrupt) throws Exception {
        final SQLException exitFailure = new SQLException("restoring READ_COMMITTED failed");
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);

        try {
            final SqlTransaction middle = JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE);
            JdbcUtil.beginTransaction(dataSource, IsolationLevel.REPEATABLE_READ); // left open
            doAnswer(invocation -> {
                throw interrupt;
            }).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            doThrow(exitFailure).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

            final Outcome outcome = outcomeOf(assertThrows(UncheckedSQLException.class, middle::commit));

            assertSame(exitFailure, outcome.thrown().getCause());
            assertFalse(middle.isCompleted()); // left open for its cleanup call
            middle.rollbackIfNotCommitted();
            assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
            return outcome;
        } finally {
            outer.rollbackIfNotCommitted();
        }
    }

    // exitLeakedScopesAbove: the forced exits of two scopes left open both fail; the second (interrupted) one is attached to
    // the first, which propagates after the outermost scope rolled back.
    private Outcome rollbackWithTwoFailingLeakedScopeExits(final InterruptedException interrupt) throws Exception {
        final IOException firstFailure = new IOException("restoring SERIALIZABLE failed");
        final SqlTransaction outer = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);

        try {
            JdbcUtil.beginTransaction(dataSource, IsolationLevel.SERIALIZABLE); // left open
            JdbcUtil.beginTransaction(dataSource, IsolationLevel.REPEATABLE_READ); // left open
            doAnswer(invocation -> {
                throw firstFailure;
            }).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            doAnswer(invocation -> {
                throw interrupt;
            }).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

            final Outcome outcome = outcomeOf(assertThrows(Exception.class, outer::rollbackIfNotCommitted));

            assertSame(firstFailure, outcome.thrown());
            assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
            verify(connection).rollback();
            verify(connection).close();
            return outcome;
        } finally {
            outer.rollbackIfNotCommitted();
        }
    }

    // executeRollback of a participating transaction -> complete(markFailure): the failure to mark the Spring transaction
    // rollback-only propagates; the release of the connection (to Spring) is interrupted.
    private Outcome participatingRollbackWithInterruptedRelease(final InterruptedException interrupt) throws Exception {
        final TransactionContext context;

        try (MockedStatic<SpringTransactionOwners> owners = Mockito.mockStatic(SpringTransactionOwners.class)) {
            owners.when(() -> SpringTransactionOwners.require(null)).thenReturn(new SpringTransactionOwners.Owner(() -> false, "unit fixture"));
            context = new TransactionContext(dataSource, connection, IsolationLevel.DEFAULT, SqlTransaction.CreatedBy.JDBC_UTIL, true, true);
        }

        final SqlTransaction transaction = context.enterScope(IsolationLevel.DEFAULT);
        TransactionContext.putTransaction(context);
        final IllegalStateException markFailure = new IllegalStateException("cannot mark");
        final Outcome outcome;

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.markSpringTransactionRollbackOnly(dataSource)).thenThrow(markFailure);
            jdbcUtil.when(() -> JdbcUtil.releaseSpringManagedConnection(connection, dataSource)).thenAnswer(invocation -> {
                throw interrupt;
            });

            outcome = outcomeOf(assertThrows(IllegalStateException.class, transaction::rollbackIfNotCommitted));

            jdbcUtil.verify(() -> JdbcUtil.releaseSpringManagedConnection(connection, dataSource));
        }

        assertSame(markFailure, outcome.thrown());
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, transaction.status());
        assertNull(TransactionContext.getTransaction(dataSource, SqlTransaction.CreatedBy.JDBC_UTIL));
        verify(connection, never()).rollback();
        return outcome;
    }

    // The flag is left alone for an InterruptedException that propagates as the primary failure: its catcher decides.
    @ParameterizedTest(name = "commit={0}")
    @ValueSource(booleans = { true, false })
    void interruptedExceptionPropagatingAsThePrimaryFailureLeavesTheInterruptFlagAlone(final boolean commit) throws Exception {
        final InterruptedException interrupt = new InterruptedException("interrupted");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);

        if (commit) {
            // The commit succeeds; the connection cleanup fails.
            doAnswer(invocation -> {
                throw interrupt;
            }).when(connection).setAutoCommit(true);
        } else {
            doAnswer(invocation -> {
                throw interrupt;
            }).when(connection).rollback();
        }

        assertSame(interrupt, assertThrows(Exception.class, commit ? transaction::commit : transaction::rollbackIfNotCommitted));

        assertFalse(Thread.interrupted(), "an InterruptedException that propagates is the caller's to handle");
        assertEquals(commit ? SqlTransaction.Status.COMMITTED : SqlTransaction.Status.FAILED_ROLLBACK, transaction.status());
        verify(connection).close();
        assertFalse(JdbcUtil.isInTransaction(dataSource));
    }
}
