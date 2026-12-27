package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerThrowingErrorOn;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.core.InfrastructureProxy;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.SqlTransaction.CreatedBy;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;

class TransactionContextTest extends TestBase {

    @AfterEach
    void cleanUpSpringThreadState() {
        Thread.interrupted();

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        for (final Object key : new ArrayList<>(TransactionSynchronizationManager.getResourceMap().keySet())) {
            TransactionSynchronizationManager.unbindResourceIfPossible(key);
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Table("tx_ctx_fix_row")
    public static class Row {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    @DaoConfig(callGenerateIdForInsertIfIdNotSet = true)
    interface RowDao extends CrudDao<Row, Long, RowDao> {
        AtomicLongSequence SEQ = new AtomicLongSequence();

        @Override
        default Long generateId() {
            return SEQ.next();
        }
    }

    static final class AtomicLongSequence {
        private final AtomicInteger counter = new AtomicInteger(100);

        long next() {
            return counter.incrementAndGet();
        }
    }

    private static final class SpringAlias extends DelegatingDataSource implements InfrastructureProxy {
        SpringAlias(final DataSource target) {
            super(target);
        }

        @Override
        public Object getWrappedObject() {
            return getTargetDataSource();
        }
    }

    // ---- Status visibility while completing and concurrent readers ----

    @ParameterizedTest
    @CsvSource({ "true, false, false, COMMITTED", "true, true, false, ROLLED_BACK", "true, true, true, FAILED_ROLLBACK", "false, false, false, ROLLED_BACK",
            "false, false, true, FAILED_ROLLBACK" })
    void completedTransactionIsNotReportedAsCompleting(final boolean commit, final boolean commitFails, final boolean rollbackFails,
            final SqlTransaction.Status expected) throws Exception {
        final Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(conn);
        if (commitFails) {
            doThrow(new SQLException("commit")).when(conn).commit();
        }
        if (rollbackFails) {
            doThrow(new SQLException("rollback")).when(conn).rollback();
        }

        final SqlTransaction tx = JdbcUtil.beginTransaction(ds);
        if (commitFails || rollbackFails) {
            assertThrows(UncheckedSQLException.class, commit ? tx::commit : tx::close);
        } else if (commit) {
            tx.commit();
        } else {
            tx.close();
        }

        assertEquals(expected, tx.status());
        final String message = assertThrows(IllegalStateException.class, () -> tx.context().assertDeferredQueryCanRun()).getMessage();
        assertTrue(message.contains("has completed (status: " + expected + ")"), message);
    }

    @Test
    void healthyCommitAndRollbackNeverExposeFailedStatusWhileInFlight() throws Exception {
        final List<SqlTransaction.Status> observedDuringCommit = new CopyOnWriteArrayList<>();
        final List<SqlTransaction.Status> observedDuringRollback = new CopyOnWriteArrayList<>();
        final AtomicReference<SqlTransaction> activeTx = new AtomicReference<>();
        final AtomicReference<IllegalStateException> queryDuringCommit = new AtomicReference<>();
        final AtomicReference<IllegalStateException> reentrantCommit = new AtomicReference<>();
        final AtomicReference<IllegalStateException> queryDuringRollback = new AtomicReference<>();
        final ExecutorService reader = Executors.newSingleThreadExecutor();

        try {
            final Connection rawCommit = mock(Connection.class);
            when(rawCommit.getAutoCommit()).thenReturn(true);
            when(rawCommit.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
            final CountDownLatch commitEntered = new CountDownLatch(1);
            final CountDownLatch commitProceed = new CountDownLatch(1);
            final Connection commitConn = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                    (proxy, method, args) -> {
                        if (method.getName().equals("commit")) {
                            final SqlTransaction tx = activeTx.get();
                            observedDuringCommit.add(tx.status());
                            queryDuringCommit.set(assertThrows(IllegalStateException.class, () -> tx.context().assertDeferredQueryCanRun()));
                            reentrantCommit.set(assertThrows(IllegalStateException.class, tx::commit));
                            commitEntered.countDown();
                            assertTrue(commitProceed.await(5, TimeUnit.SECONDS));
                            return null;
                        }
                        return method.invoke(rawCommit, args);
                    });
            final DataSource commitDs = mock(DataSource.class);
            when(commitDs.getConnection()).thenReturn(commitConn);

            final SqlTransaction commitTx = JdbcUtil.beginTransaction(commitDs);
            activeTx.set(commitTx);
            final Future<?> commitFuture = reader.submit(() -> {
                commitEntered.await(5, TimeUnit.SECONDS);
                observedDuringCommit.add(commitTx.status());
                commitProceed.countDown();
                return null;
            });
            commitTx.commit();
            commitFuture.get(5, TimeUnit.SECONDS);

            assertEquals(SqlTransaction.Status.COMMITTED, commitTx.status());
            assertFalse(observedDuringCommit.contains(SqlTransaction.Status.FAILED_COMMIT), "status observed: " + observedDuringCommit);
            assertTrue(observedDuringCommit.stream().allMatch(s -> s == SqlTransaction.Status.ACTIVE));
            assertTrue(queryDuringCommit.get().getMessage().contains("is completing"), queryDuringCommit.get().getMessage());
            assertTrue(reentrantCommit.get().getMessage().contains("is completing"), reentrantCommit.get().getMessage());

            final Connection rawRollback = mock(Connection.class);
            when(rawRollback.getAutoCommit()).thenReturn(true);
            when(rawRollback.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
            final CountDownLatch rollbackEntered = new CountDownLatch(1);
            final CountDownLatch rollbackProceed = new CountDownLatch(1);
            final Connection rollbackConn = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                    (proxy, method, args) -> {
                        if (method.getName().equals("rollback")) {
                            final SqlTransaction tx = activeTx.get();
                            observedDuringRollback.add(tx.status());
                            queryDuringRollback.set(assertThrows(IllegalStateException.class, () -> tx.context().assertDeferredQueryCanRun()));
                            rollbackEntered.countDown();
                            assertTrue(rollbackProceed.await(5, TimeUnit.SECONDS));
                            return null;
                        }
                        return method.invoke(rawRollback, args);
                    });
            final DataSource rollbackDs = mock(DataSource.class);
            when(rollbackDs.getConnection()).thenReturn(rollbackConn);

            final SqlTransaction rollbackTx = JdbcUtil.beginTransaction(rollbackDs);
            activeTx.set(rollbackTx);
            final Future<?> rollbackFuture = reader.submit(() -> {
                rollbackEntered.await(5, TimeUnit.SECONDS);
                observedDuringRollback.add(rollbackTx.status());
                rollbackProceed.countDown();
                return null;
            });
            rollbackTx.rollbackIfNotCommitted();
            rollbackFuture.get(5, TimeUnit.SECONDS);

            assertEquals(SqlTransaction.Status.ROLLED_BACK, rollbackTx.status());
            assertFalse(observedDuringRollback.contains(SqlTransaction.Status.FAILED_ROLLBACK), "status observed: " + observedDuringRollback);
            assertTrue(observedDuringRollback.stream().allMatch(s -> s == SqlTransaction.Status.ACTIVE));
            assertTrue(queryDuringRollback.get().getMessage().contains("is completing"), queryDuringRollback.get().getMessage());
        } finally {
            reader.shutdownNow();
        }
    }

    // ---- Scope stack reentrancy, setup/completion callback isolation ----

    @Test
    void rollbackActionsCanChangeScopesAfterIsolationRestoreFailureOnEntryAndLeakedNestedCommit() throws SQLException {
        // Case (a): nested beginTransaction(SERIALIZABLE) where both set and restore fail.
        final DataSource dsEntry = mock(DataSource.class);
        final Connection connEntry = mock(Connection.class);
        final AtomicBoolean failIsoEntry = new AtomicBoolean(false);
        when(dsEntry.getConnection()).thenReturn(connEntry);
        when(connEntry.getAutoCommit()).thenReturn(true);
        when(connEntry.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        doAnswer(inv -> {
            if (failIsoEntry.get()) {
                throw new SQLException("isolation failed");
            }
            return null;
        }).when(connEntry).setTransactionIsolation(anyInt());

        final AtomicReference<Throwable> callbackFailureEntry = new AtomicReference<>();
        final AtomicBoolean callbackRanEntry = new AtomicBoolean(false);
        try (SqlTransaction outer = JdbcUtil.beginTransaction(dsEntry)) {
            outer.context().addRollbackAction(() -> {
                callbackRanEntry.set(true);
                try (SqlTransaction reentrant = JdbcUtil.beginTransaction(dsEntry)) {
                    reentrant.commit();
                } catch (final Throwable t) {
                    callbackFailureEntry.set(t);
                    throw t;
                }
            });
            failIsoEntry.set(true);
            assertThrows(UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(dsEntry, IsolationLevel.SERIALIZABLE));
            assertTrue(callbackRanEntry.get());
            assertNull(callbackFailureEntry.get());
            assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
        }

        // Case (b): nested middle.commit() with a leaked inner scope where restoring outer's isolation fails.
        final DataSource dsExit = mock(DataSource.class);
        final Connection connExit = mock(Connection.class);
        final AtomicBoolean failIsoExit = new AtomicBoolean(false);
        when(dsExit.getConnection()).thenReturn(connExit);
        when(connExit.getAutoCommit()).thenReturn(true);
        when(connExit.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        doAnswer(inv -> {
            if (failIsoExit.get()) {
                throw new SQLException("restore failed");
            }
            return null;
        }).when(connExit).setTransactionIsolation(anyInt());

        final AtomicReference<Throwable> callbackFailureExit = new AtomicReference<>();
        final AtomicBoolean callbackRanExit = new AtomicBoolean(false);
        try (SqlTransaction outer = JdbcUtil.beginTransaction(dsExit)) {
            outer.context().addRollbackAction(() -> {
                callbackRanExit.set(true);
                try (SqlTransaction reentrant = JdbcUtil.beginTransaction(dsExit)) {
                    reentrant.commit();
                } catch (final Throwable t) {
                    callbackFailureExit.set(t);
                    throw t;
                }
            });
            final SqlTransaction middle = JdbcUtil.beginTransaction(dsExit, IsolationLevel.SERIALIZABLE);
            // Intentionally leak inner scope so middle.commit() has leaked == true.
            JdbcUtil.beginTransaction(dsExit);
            failIsoExit.set(true);
            try {
                assertThrows(UncheckedSQLException.class, middle::commit);
                assertTrue(callbackRanExit.get());
                assertNull(callbackFailureExit.get());
                assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
            } finally {
                failIsoExit.set(false);
                middle.rollbackIfNotCommitted();
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void commitOpenScopeRollsBackAndReleasesConnectionWhenExitThrowsAfterOutermostPop() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

        final Field registrationsField = CreatedBy.class.getDeclaredField("registrations");
        registrationsField.setAccessible(true);
        final ThreadLocal<IdentityHashMap<DataSource, TransactionContext>> registrations = (ThreadLocal<IdentityHashMap<DataSource, TransactionContext>>) registrationsField
                .get(CreatedBy.JDBC_UTIL);

        final AssertionError exitBoom = new AssertionError("replace failed after pop");
        final AtomicBoolean failRemove = new AtomicBoolean(false);
        final IdentityHashMap<DataSource, TransactionContext> failingMap = new IdentityHashMap<>() {
            private static final long serialVersionUID = 1L;

            @Override
            public TransactionContext remove(final Object key) {
                if (failRemove.get() && key == ds) {
                    failRemove.set(false);
                    throw exitBoom;
                }
                return super.remove(key);
            }
        };

        registrations.set(failingMap);
        try {
            final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
            failRemove.set(true);
            final AssertionError thrown = assertThrows(AssertionError.class, outer::commit);
            assertSame(exitBoom, thrown);
            assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
            verify(conn, never()).commit();
            verify(conn).rollback();
            verify(conn).close();
            // outer.close() must remain a safe no-op after markCompleted() + rollback.
            outer.close();
        } finally {
            registrations.remove();
        }
    }

    @Test
    void reentrantNestedCommitDuringExitLogReportsCannotChangeScopes() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

        final AtomicReference<IllegalStateException> reentrantFailure = new AtomicReference<>();
        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds);
             SqlTransaction nested = JdbcUtil.beginTransaction(ds)) {
            FailingLogAppender.withAppender(SqlTransaction.class, "Left nested transaction scope", new AtomicInteger(),
                    () -> reentrantFailure.set(assertThrows(IllegalStateException.class, nested::commit)), nested::commit);
            outer.commit();
        }
        assertTrue(reentrantFailure.get().getMessage().contains("cannot change scopes during another scope change"),
                "unexpected message: " + reentrantFailure.get().getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void nestedRollbackCannotBeCommittedByAnIsolationCallback(final boolean commit) throws SQLException {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        try (SqlTransaction outer = JdbcUtil.beginTransaction(source, IsolationLevel.READ_COMMITTED)) {
            final SqlTransaction nested = JdbcUtil.beginTransaction(source, IsolationLevel.SERIALIZABLE);
            final AtomicInteger callbacks = new AtomicInteger();
            doAnswer(invocation -> {
                callbacks.incrementAndGet();
                assertThrows(IllegalStateException.class, commit ? outer::commit : outer::close);
                return null;
            }).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            nested.close();
            assertEquals(1, callbacks.get());
            assertFalse(outer.isCompleted());
            assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
            assertThrows(RollbackOnlyException.class, outer::commit);
        }
        verify(connection, never()).commit();
        verify(connection).rollback();
        verify(connection).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "Entered transaction scope", "Left nested transaction scope", "was never completed" })
    void appenderCannotRemoveTheOuterScopeDuringAStackChange(final String entry) throws SQLException {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        final AtomicReference<Throwable> callback = new AtomicReference<>();
        final AtomicInteger calls = new AtomicInteger();
        try (SqlTransaction outer = JdbcUtil.beginTransaction(source)) {
            FailingLogAppender.withAppender(SqlTransaction.class, entry, calls, () -> {
                try {
                    outer.close();
                } catch (final Throwable e) {
                    callback.set(e);
                }
            }, () -> {
                final SqlTransaction nested = JdbcUtil.beginTransaction(source);
                if (entry.equals("was never completed")) {
                    assertThrows(RollbackOnlyException.class, outer::commit);
                } else {
                    nested.commit();
                    outer.commit();
                }
                assertTrue(nested.isCompleted());
            });
            assertEquals(1, calls.get());
            assertInstanceOf(IllegalStateException.class, callback.get());
            assertTrue(outer.isCompleted());
        }
        assertNull(CreatedBy.JDBC_UTIL.current(source));
        verify(connection).close();
    }

    @Test
    void callbackCannotInsertANewScopeBetweenPoppingAndRestoringIsolation() throws SQLException {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        try (SqlTransaction outer = JdbcUtil.beginTransaction(source)) {
            final SqlTransaction nested = JdbcUtil.beginTransaction(source, IsolationLevel.SERIALIZABLE);
            doAnswer(invocation -> {
                assertThrows(IllegalStateException.class, () -> JdbcUtil.beginTransaction(source));
                return null;
            }).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            nested.commit();
            verify(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            // After the change completes, the same transaction still accepts ordinary nested work.
            try (SqlTransaction next = JdbcUtil.beginTransaction(source)) {
                next.commit();
            }
            outer.commit();
        }
        verify(connection).commit();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void cleanupOfALeakedScopeCannotBeCompletedAgainFromARollbackAction(final boolean commit) throws SQLException {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        final SqlTransaction outer = JdbcUtil.beginTransaction(source);
        final SqlTransaction leaked = JdbcUtil.beginTransaction(source);
        leaked.context().addRollbackAction(outer::close);

        if (commit) {
            assertThrows(RollbackOnlyException.class, outer::commit);
        } else {
            outer.close();
        }

        assertTrue(leaked.isCompleted());
        assertTrue(outer.isCompleted());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
        assertNull(CreatedBy.JDBC_UTIL.current(source));
        verify(connection).rollback();
        verify(connection).close();
    }

    // ---- TRANSACTION_NONE isolation restoration ----

    @Test
    public void testDefaultIsolationTransactionDoesNotResetToTransactionNone() throws SQLException {
        final Connection conn = noneReportingConnection();

        try (SqlTransaction tran = JdbcUtil.beginTransaction(dataSourceOf(conn), IsolationLevel.DEFAULT)) {
            tran.commit();
        }

        verify(conn).commit();
        verify(conn, never()).setTransactionIsolation(Connection.TRANSACTION_NONE);
        verify(conn).setAutoCommit(true);
        verify(conn).close();
    }

    @Test
    public void testRolledBackDefaultIsolationTransactionDoesNotResetToTransactionNone() throws SQLException {
        final Connection conn = noneReportingConnection();

        try (SqlTransaction tran = JdbcUtil.beginTransaction(dataSourceOf(conn), IsolationLevel.DEFAULT)) {
            tran.rollback();
        }

        verify(conn).rollback();
        verify(conn, never()).setTransactionIsolation(anyInt());
        verify(conn).close();
    }

    @Test
    public void testNestedScopeOnDriverIgnoringLevelsCommitsWithoutResettingToTransactionNone() throws SQLException {
        final Connection conn = noneReportingConnection();
        final DataSource ds = dataSourceOf(conn);

        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.DEFAULT)) {
            try (SqlTransaction nested = JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE)) {
                assertEquals(2, outer.context().depth());
                nested.commit();
            }

            assertEquals(SqlTransaction.Status.ACTIVE, outer.status());
            outer.commit();
            assertEquals(SqlTransaction.Status.COMMITTED, outer.status());
        }

        verify(conn).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        verify(conn, never()).setTransactionIsolation(Connection.TRANSACTION_NONE);
        verify(conn).commit();
    }

    @Test
    public void testRejectedNestedLevelDoesNotMarkRollbackOnlyWhenNothingChanged() throws SQLException {
        final Connection conn = noneReportingConnection();
        doThrow(new SQLException("SERIALIZABLE not supported")).when(conn).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);

        final DataSource ds = dataSourceOf(conn);

        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.DEFAULT)) {
            assertThrows(UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE));
            assertEquals(1, outer.context().depth());

            assertEquals(SqlTransaction.Status.ACTIVE, outer.status());
            outer.commit();
            assertEquals(SqlTransaction.Status.COMMITTED, outer.status());
        }

        verify(conn, never()).setTransactionIsolation(Connection.TRANSACTION_NONE);
        verify(conn).commit();
    }

    @Test
    void rejectedInitialLevelDoesNotTryToRestoreNone() throws SQLException {
        final Connection conn = noneReportingConnection();
        final SQLException rejected = new SQLException("SERIALIZABLE not supported");
        doThrow(rejected).when(conn).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        final DataSource ds = dataSourceOf(conn);

        assertThrows(UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE));
        assertEquals(0, rejected.getSuppressed().length);
        verify(conn, never()).setTransactionIsolation(Connection.TRANSACTION_NONE);
        verify(conn).close();
    }

    @Test
    void nestedCloseWithoutCommitRollsBackWithoutRestoringNone() throws SQLException {
        final Connection conn = noneReportingConnection();
        final DataSource ds = dataSourceOf(conn);
        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.DEFAULT)) {
            try (SqlTransaction nested = JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE)) {
                assertEquals(2, outer.context().depth());
            }
            assertEquals(1, outer.context().depth());
            assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
        }
        verify(conn).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        verify(conn, never()).setTransactionIsolation(Connection.TRANSACTION_NONE);
        verify(conn).rollback();
    }

    @Test
    public void testChangedLevelIsStillRestoredWhenOriginalWasTransactionNone() throws SQLException {
        final Connection conn = mock(Connection.class);
        final AtomicInteger level = new AtomicInteger(Connection.TRANSACTION_NONE);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenAnswer(invocation -> level.get());
        doAnswer(invocation -> {
            level.set(invocation.getArgument(0));
            return null;
        }).when(conn).setTransactionIsolation(anyInt());

        try (SqlTransaction tran = JdbcUtil.beginTransaction(dataSourceOf(conn), IsolationLevel.READ_COMMITTED)) {
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, level.get());
            tran.commit();
        }

        verify(conn, times(1)).setTransactionIsolation(Connection.TRANSACTION_NONE);
        assertEquals(Connection.TRANSACTION_NONE, level.get());
    }

    // ---- Failure wrapping errors and VirtualMachineError precedence ----

    @Test
    void failedCommitIsRolledBackAndReleasedWhenFailureWrappingThrowsOom() throws SQLException {
        final Connection conn = mock(Connection.class);
        final AtomicInteger rollbackActions = new AtomicInteger();
        final SqlTransaction tx = beginWithRollbackAction(conn, rollbackActions);
        doThrow(new SQLException("commit")).when(conn).commit();

        failingToWrap(tx::commit);

        assertEquals(SqlTransaction.Status.ROLLED_BACK, tx.status());
        assertEquals(1, rollbackActions.get());
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void outOfMemoryErrorOfTheRollbackWinsOverTheFailedCommit() throws SQLException {
        final Connection conn = mock(Connection.class);
        final AtomicInteger rollbackActions = new AtomicInteger();
        final SqlTransaction tx = beginWithRollbackAction(conn, rollbackActions);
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
        final Connection conn = mock(Connection.class);
        final AtomicInteger rollbackActions = new AtomicInteger();
        final SqlTransaction tx = beginWithRollbackAction(conn, rollbackActions);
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
    void failedRollbackIsAbortedAndReleasedWhenFailureWrappingThrowsOom() throws SQLException {
        final Connection conn = mock(Connection.class);
        final AtomicInteger rollbackActions = new AtomicInteger();
        final SqlTransaction tx = beginWithRollbackAction(conn, rollbackActions);
        doThrow(new SQLException("rollback")).when(conn).rollback();

        failingToWrap(tx::rollback);

        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, tx.status());
        assertEquals(1, rollbackActions.get());
        verify(conn).abort(any());
        verify(conn).close();
    }

    // ---- Log appender failures and VirtualMachineError precedence ----

    @Test
    void failingAppenderCannotStrandScopesOrPreventCommitAndRelease() throws SQLException {
        final Connection connection = standardConnection();
        final DataSource source = dataSourceOf(connection);
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger actions = new AtomicInteger();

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
        assertNull(TransactionContext.getTransaction(source, CreatedBy.JDBC_UTIL));
        verify(connection).commit();
        verify(connection, never()).rollback();
        verify(connection).setAutoCommit(true);
        verify(connection).close();
    }

    @Test
    void failureAtCommitDoesNotHideTheDriverFailureOrSkipRollback() throws SQLException {
        final Connection connection = standardConnection();
        final DataSource source = dataSourceOf(connection);
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger actions = new AtomicInteger();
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
        final Connection connection = standardConnection();
        final DataSource source = dataSourceOf(connection);
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger actions = new AtomicInteger();
        final SqlTransaction outer = JdbcUtil.beginTransaction(source);
        final SqlTransaction leaked = JdbcUtil.beginTransaction(source);
        leaked.context().addRollbackAction(actions::incrementAndGet);

        withLoggerFailingOn(SqlTransaction.class, "was never completed", failures, () -> assertThrows(RollbackOnlyException.class, outer::commit));

        assertTrue(failures.get() > 0);
        assertTrue(leaked.isCompleted());
        assertEquals(1, actions.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
        assertNull(TransactionContext.getTransaction(source, CreatedBy.JDBC_UTIL));
        verify(connection).rollback();
        verify(connection).close();
    }

    @Test
    void failureLoggingCleanupErrorsDoesNotAbandonSubsequentSteps() throws SQLException {
        final Connection connection = standardConnection();
        final DataSource source = dataSourceOf(connection);
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger actions = new AtomicInteger();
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

    @Test
    void postCommitWarningSaysRollbackSucceededWhenRollbackActionFails() throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
        doThrow(new SQLException("commit boom")).when(conn).commit();

        final AtomicInteger matched = new AtomicInteger();
        final List<String> warnings = new ArrayList<>();
        final AssertionError actionError = new AssertionError("action boom");
        final SqlTransaction tx = JdbcUtil.beginTransaction(ds);
        tx.context().addRollbackAction(() -> {
            throw actionError;
        });

        FailingLogAppender.withAppender(SqlTransaction.class, "Rollback succeeded after failed commit", matched, () -> warnings.add("matched"),
                () -> assertThrows(UncheckedSQLException.class, tx::commit));

        assertEquals(SqlTransaction.Status.ROLLED_BACK, tx.status());
        assertEquals(1, matched.get());
        assertEquals(1, warnings.size());
    }

    @Test
    void appenderVirtualMachineErrorOfTheCommitFailureWarningWins() throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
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
        final Connection conn = standardConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(dataSourceOf(conn));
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
        final Connection outerConn = standardConnection();
        final Connection leakedConn = standardConnection();
        final DataSource ds = mock(DataSource.class);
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
            assertSame(outer.context(), CreatedBy.JDBC_UTIL.current(ds));
            assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
            verify(leakedConn).rollback();
            verify(leakedConn).close();
            outer.commit();
        }
        verify(outerConn).commit();
    }

    @Test
    void appenderVirtualMachineErrorOfTheRollbackFailureWarningWins() throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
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

    @Test
    void deferredAppenderVirtualMachineErrorOfALeakedScopeWinsOverTheLeakFailure() throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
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

    @Test
    void deferredOrdinaryAppenderErrorOfALeakedScopeStaysSuppressed() throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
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

    @Test
    void appenderErrorNeverSkipsCleanupOrMasksPrimaryFailure() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

        final AtomicInteger errors = new AtomicInteger();

        // 1. Constructor log throws AssertionError -> connection state restored & connection closed, no leak.
        withLoggerThrowingErrorOn(SqlTransaction.class, "Started transaction", errors, () -> new AssertionError("appender-start"),
                () -> assertThrows(AssertionError.class, () -> JdbcUtil.beginTransaction(ds)));
        assertEquals(1, errors.get());
        verify(conn).setAutoCommit(false);
        verify(conn).setAutoCommit(true);
        verify(conn).close();
        assertNull(TransactionContext.getTransaction(ds, CreatedBy.JDBC_UTIL));

        // 2. enterScope log AND JdbcUtil reuse log throwing AssertionError -> isolation restored, no leaked scope on _openScopes.
        final Connection conn2 = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn2);
        when(conn2.getAutoCommit()).thenReturn(true);
        when(conn2.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

        final SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.READ_COMMITTED);
        withLoggerThrowingErrorOn(SqlTransaction.class, "Entered transaction scope", errors, () -> new AssertionError("appender-enter"),
                () -> assertThrows(AssertionError.class, () -> JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE)));
        verify(conn2).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        verify(conn2).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        assertEquals(1, outer.context().depth(), "failed enterScope log must not leave a leaked scope");

        withLoggerThrowingErrorOn(JdbcUtil.class, "Reusing existing SqlTransaction", errors, () -> new AssertionError("appender-reuse"),
                () -> assertThrows(AssertionError.class, () -> JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE)));
        verify(conn2, times(2)).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        verify(conn2, times(2)).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        assertEquals(1, outer.context().depth(), "failed reuse log must not leave a leaked scope");
        outer.commit();
        verify(conn2).commit();
        verify(conn2).close();

        // 3. commit fails with SQLException AND logger throws AssertionError -> SQLException stays primary, rollback & close still run.
        final Connection conn3 = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn3);
        when(conn3.getAutoCommit()).thenReturn(true);
        when(conn3.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        final SQLException commitSqlEx = new SQLException("commit-boom");
        doThrow(commitSqlEx).when(conn3).commit();

        final AtomicInteger rollbackActions = new AtomicInteger();
        final SqlTransaction tx3 = JdbcUtil.beginTransaction(ds);
        tx3.context().addRollbackAction(rollbackActions::incrementAndGet);

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to commit", errors, () -> new AssertionError("appender-commit"), () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, tx3::commit);
            assertSame(commitSqlEx, thrown.getCause(), "primary commit SQLException must not be masked by appender Error");
        });
        assertEquals(1, rollbackActions.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, tx3.status());
        verify(conn3).rollback();
        verify(conn3).close();

        // 4. executeRollback & resetAndCloseConnection logs throw AssertionError -> rollback, actions, and close still run.
        final Connection conn4 = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn4);
        when(conn4.getAutoCommit()).thenReturn(true);
        when(conn4.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        final SQLException resetSql = new SQLException("reset-failed");
        doThrow(resetSql).when(conn4).setAutoCommit(true);

        final AtomicInteger rb4 = new AtomicInteger();
        final AtomicInteger rbErrors = new AtomicInteger();
        final SqlTransaction tx4 = JdbcUtil.beginTransaction(ds);
        tx4.context().addRollbackAction(rb4::incrementAndGet);

        final AssertionError rollbackLog = new AssertionError("appender-rollback");
        final AssertionError resetLog = new AssertionError("appender-reset");
        withLoggerThrowingErrorOn(SqlTransaction.class, "", rbErrors, () -> rbErrors.get() == 1 ? rollbackLog : resetLog,
                () -> assertSame(rollbackLog, assertThrows(AssertionError.class, tx4::rollback)));
        assertEquals(List.of(resetLog), List.of(rollbackLog.getSuppressed()));
        assertEquals(List.of(resetSql), List.of(resetLog.getSuppressed()));
        assertTrue(rbErrors.get() >= 2, "both rollback-success and reset-autoCommit appender errors must be hit");
        assertEquals(1, rb4.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, tx4.status());
        verify(conn4).rollback();
        verify(conn4).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        verify(conn4).close();
    }

    @Test
    void exitScopeAndLeakedScopeAppenderErrorsPreserveStateAndPrimaryFailures() throws SQLException {
        // 1a. exitScope "Left nested transaction scope" on normal nested commit() -> marks scope committed, keeps ACTIVE.
        final Connection conn1 = standardConnection();
        final DataSource ds1 = dataSourceOf(conn1);
        final SqlTransaction outer1 = JdbcUtil.beginTransaction(ds1, IsolationLevel.READ_COMMITTED);
        final SqlTransaction inner1 = JdbcUtil.beginTransaction(ds1, IsolationLevel.READ_COMMITTED);
        final AssertionError leftErr1 = new AssertionError("left-nested-normal");
        final AtomicInteger errors1 = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Left nested transaction scope", errors1, () -> leftErr1,
                () -> assertSame(leftErr1, assertThrows(AssertionError.class, inner1::commit)));
        assertEquals(1, errors1.get());
        assertTrue(inner1.isCompleted());
        assertTrue(inner1.isCommitted(), "nested scope must be marked committed even if debug exit log throws Error");
        assertEquals(SqlTransaction.Status.ACTIVE, outer1.status());
        assertEquals(1, outer1.context().depth());
        assertDoesNotThrow(inner1::close);
        outer1.commit();
        assertEquals(SqlTransaction.Status.COMMITTED, outer1.status());
        verify(conn1).commit();
        verify(conn1).close();

        // 1b. exitScope "Left nested transaction scope" on participating nested commit() after Spring tx completed ->
        // springCommitFailure() is NOT skipped and stays primary with debug log Error suppressed.
        final JdbcDataSource h2Ds = newH2DataSource();
        try (Connection keeper = h2Ds.getConnection()) {
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(h2Ds);
            final AtomicReference<SqlTransaction> pOuter = new AtomicReference<>();
            final AtomicReference<SqlTransaction> pInner = new AtomicReference<>();

            new TransactionTemplate(manager).executeWithoutResult(status -> {
                pOuter.set(JdbcUtil.beginTransaction(h2Ds));
                pInner.set(JdbcUtil.beginTransaction(h2Ds));
            });

            final AssertionError leftSpringErr = new AssertionError("left-nested-spring");
            final AtomicInteger errorsSpring = new AtomicInteger();
            withLoggerThrowingErrorOn(SqlTransaction.class, "Left nested transaction scope", errorsSpring, () -> leftSpringErr, () -> {
                final IllegalStateException thrown = assertThrows(IllegalStateException.class, pInner.get()::commit);
                assertTrue(List.of(thrown.getSuppressed()).contains(leftSpringErr));
            });
            assertEquals(1, errorsSpring.get());
            assertTrue(pInner.get().isCompleted());
            assertFalse(pInner.get().isCommitted());
            assertThrows(IllegalStateException.class, pOuter.get()::close);
            assertNull(TransactionContext.getTransaction(h2Ds, CreatedBy.JDBC_UTIL));
        }

        // 1c. exitScope "Left nested transaction scope" on leaked nested commit() -> leakedScopeException() stays primary.
        final Connection conn1c = standardConnection();
        final DataSource ds1c = dataSourceOf(conn1c);
        final SqlTransaction outer1c = JdbcUtil.beginTransaction(ds1c);
        final SqlTransaction middle1c = JdbcUtil.beginTransaction(ds1c);
        final SqlTransaction leaked1c = JdbcUtil.beginTransaction(ds1c);
        final AtomicInteger errors1c = new AtomicInteger();
        final AssertionError leftErr1cA = new AssertionError("left-nested-leaked-a");
        final AssertionError leftErr1cB = new AssertionError("left-nested-leaked-b");

        withLoggerThrowingErrorOn(SqlTransaction.class, "Left nested transaction scope", errors1c, () -> errors1c.get() == 1 ? leftErr1cA : leftErr1cB, () -> {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, middle1c::commit);
            assertFalse(thrown instanceof RollbackOnlyException);
            assertTrue(List.of(thrown.getSuppressed()).contains(leftErr1cA));
            assertTrue(List.of(leftErr1cA.getSuppressed()).contains(leftErr1cB));
        });
        assertEquals(2, errors1c.get());
        assertTrue(leaked1c.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer1c.status());
        assertEquals(1, outer1c.context().depth());
        outer1c.close();

        // 1d. exitScope "Left nested transaction scope" on leaked nested commit() with semantic leakExitFailure ->
        // leakExitFailure stays primary with leakedScopeException() and debug log Errors suppressed.
        final Connection conn1d = standardConnection();
        final DataSource ds1d = dataSourceOf(conn1d);
        final SqlTransaction outer1d = JdbcUtil.beginTransaction(ds1d, IsolationLevel.READ_COMMITTED);
        final SqlTransaction middle1d = JdbcUtil.beginTransaction(ds1d, IsolationLevel.READ_COMMITTED);
        final SqlTransaction leaked1d = JdbcUtil.beginTransaction(ds1d, IsolationLevel.SERIALIZABLE);
        final RuntimeException isoRt = new RuntimeException("iso-restore-runtime");
        doThrow(isoRt).when(conn1d).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AtomicInteger errors1d = new AtomicInteger();
        final AssertionError leftErr1dA = new AssertionError("left-nested-iso-a");
        final AssertionError leftErr1dB = new AssertionError("left-nested-iso-b");

        withLoggerThrowingErrorOn(SqlTransaction.class, "Left nested transaction scope", errors1d, () -> errors1d.get() == 1 ? leftErr1dA : leftErr1dB, () -> {
            final RuntimeException thrown = assertThrows(RuntimeException.class, middle1d::commit);
            assertSame(isoRt, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(leftErr1dA));
            assertTrue(List.of(thrown.getSuppressed()).contains(leftErr1dB));
            assertTrue(List.of(thrown.getSuppressed()).stream().anyMatch(IllegalStateException.class::isInstance));
        });
        assertTrue(leaked1d.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer1d.status());
        doNothing().when(conn1d).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        outer1d.close();

        // 2a. exitScope "Failed to restore isolation level" on unforced exit (nested commit) -> UncheckedSQLException primary, scope stays open.
        final Connection conn2a = standardConnection();
        final DataSource ds2a = dataSourceOf(conn2a);
        final SqlTransaction outer2a = JdbcUtil.beginTransaction(ds2a, IsolationLevel.READ_COMMITTED);
        final SqlTransaction inner2a = JdbcUtil.beginTransaction(ds2a, IsolationLevel.SERIALIZABLE);
        final SQLException restoreSql2a = new SQLException("restore-iso-unforced");
        doThrow(restoreSql2a).when(conn2a).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError isoWarnErr2a = new AssertionError("iso-warn-unforced");
        final AtomicInteger errors2a = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to restore isolation level", errors2a, () -> isoWarnErr2a, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, inner2a::commit);
            assertSame(restoreSql2a, thrown.getCause());
            assertTrue(List.of(thrown.getSuppressed()).contains(isoWarnErr2a));
        });
        assertEquals(1, errors2a.get());
        assertFalse(inner2a.isCompleted(), "unforced exit isolation failure must leave scope open for retry");
        assertEquals(2, outer2a.context().depth());
        inner2a.close();
        outer2a.close();

        // 2b. exitScope "Failed to restore isolation level" on forced exit (nested rollback & leaked outermost commit).
        final Connection conn2b = standardConnection();
        final DataSource ds2b = dataSourceOf(conn2b);
        final SqlTransaction outer2b = JdbcUtil.beginTransaction(ds2b, IsolationLevel.READ_COMMITTED);
        final SqlTransaction inner2b = JdbcUtil.beginTransaction(ds2b, IsolationLevel.SERIALIZABLE);
        final AtomicBoolean rbRan2b = new AtomicBoolean();
        outer2b.context().addRollbackAction(() -> rbRan2b.set(true));
        doThrow(new SQLException("restore-iso-forced")).when(conn2b).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError isoWarnErr2b = new AssertionError("iso-warn-forced");
        final AtomicInteger errors2b = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to restore isolation level", errors2b, () -> isoWarnErr2b,
                () -> assertSame(isoWarnErr2b, assertThrows(AssertionError.class, inner2b::rollback)));
        assertEquals(1, errors2b.get());
        assertTrue(inner2b.isCompleted());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer2b.status());
        assertEquals(1, outer2b.context().depth());
        assertTrue(rbRan2b.get());
        outer2b.close();

        final Connection conn2c = standardConnection();
        final DataSource ds2c = dataSourceOf(conn2c);
        final SqlTransaction outer2c = JdbcUtil.beginTransaction(ds2c, IsolationLevel.READ_COMMITTED);
        final SqlTransaction leaked2c = JdbcUtil.beginTransaction(ds2c, IsolationLevel.SERIALIZABLE);
        doThrow(new SQLException("restore-iso-leaked")).when(conn2c).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError isoWarnErr2c = new AssertionError("iso-warn-leaked");
        final AtomicInteger errors2c = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to restore isolation level", errors2c, () -> isoWarnErr2c, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outer2c::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(isoWarnErr2c), "forced-exit isolation log Error must not demote RollbackOnlyException");
        });
        assertTrue(leaked2c.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer2c.status());
        verify(conn2c).rollback();
        verify(conn2c).close();

        // 3a. exitLeakedScopesAbove "was never completed" on outermost commit() -> RollbackOnlyException stays primary.
        final Connection conn3a = standardConnection();
        final DataSource ds3a = dataSourceOf(conn3a);
        final SqlTransaction outer3a = JdbcUtil.beginTransaction(ds3a);
        final SqlTransaction leaked3a = JdbcUtil.beginTransaction(ds3a);
        final AssertionError leakWarn3a = new AssertionError("leak-warn-commit-ok");
        final AtomicInteger errors3a = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", errors3a, () -> leakWarn3a, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outer3a::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(leakWarn3a));
        });
        assertEquals(1, errors3a.get());
        assertTrue(leaked3a.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer3a.status());
        verify(conn3a).rollback();
        verify(conn3a).close();

        // 3b. exitLeakedScopesAbove "was never completed" on outermost commit() when rollback fails -> UncheckedSQLException stays primary.
        final Connection conn3b = standardConnection();
        final DataSource ds3b = dataSourceOf(conn3b);
        final SQLException rbBoom3b = new SQLException("rb-boom-3b");
        doThrow(rbBoom3b).when(conn3b).rollback();
        final SqlTransaction outer3b = JdbcUtil.beginTransaction(ds3b);
        JdbcUtil.beginTransaction(ds3b); // leaked
        final AssertionError leakWarn3b = new AssertionError("leak-warn-commit-fail");
        final AtomicInteger errors3b = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", errors3b, () -> leakWarn3b, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, outer3b::commit);
            assertSame(rbBoom3b, thrown.getCause());
            assertTrue(List.of(thrown.getSuppressed()).contains(leakWarn3b));
            assertTrue(List.of(thrown.getSuppressed()).stream().anyMatch(IllegalStateException.class::isInstance));
        });
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, outer3b.status());
        verify(conn3b).close();

        // 3c. exitLeakedScopesAbove "was never completed" on outermost rollback() when rollback fails -> UncheckedSQLException stays primary.
        final Connection conn3c = standardConnection();
        final DataSource ds3c = dataSourceOf(conn3c);
        final SQLException rbBoom3c = new SQLException("rb-boom-3c");
        doThrow(rbBoom3c).when(conn3c).rollback();
        final SqlTransaction outer3c = JdbcUtil.beginTransaction(ds3c);
        JdbcUtil.beginTransaction(ds3c); // leaked
        final AssertionError leakWarn3c = new AssertionError("leak-warn-rb-fail");
        final AtomicInteger errors3c = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", errors3c, () -> leakWarn3c, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, outer3c::rollback);
            assertSame(rbBoom3c, thrown.getCause());
            assertTrue(List.of(thrown.getSuppressed()).contains(leakWarn3c));
        });
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, outer3c.status());
        verify(conn3c).close();

        // 3d. exitLeakedScopesAbove "was never completed" on outermost rollback() when rollback succeeds -> rollback & close run, log Error propagates.
        final Connection conn3d = standardConnection();
        final DataSource ds3d = dataSourceOf(conn3d);
        final SqlTransaction outer3d = JdbcUtil.beginTransaction(ds3d);
        JdbcUtil.beginTransaction(ds3d); // leaked
        final AssertionError leakWarn3d = new AssertionError("leak-warn-rb-ok");
        final AtomicInteger errors3d = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", errors3d, () -> leakWarn3d,
                () -> assertSame(leakWarn3d, assertThrows(AssertionError.class, outer3d::rollback)));
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer3d.status());
        verify(conn3d).rollback();
        verify(conn3d).close();
    }

    @Test
    void commitRollbackAndActionAppenderErrorsPreservePrimaryFailures() throws SQLException {
        // 1. commit on MARKED_ROLLBACK ("will be rolled back because it is marked for rollback only")
        final Connection connMrOk = standardConnection();
        final DataSource dsMrOk = dataSourceOf(connMrOk);
        final SqlTransaction outerMrOk = JdbcUtil.beginTransaction(dsMrOk);
        final SqlTransaction innerMrOk = JdbcUtil.beginTransaction(dsMrOk);
        innerMrOk.rollback();
        final AssertionError mrLogErrOk = new AssertionError("marked-rollback-log-ok");
        final AtomicInteger mrErrorsOk = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "will be rolled back because it is marked for rollback only", mrErrorsOk, () -> mrLogErrOk, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outerMrOk::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(mrLogErrOk));
        });
        assertEquals(1, mrErrorsOk.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outerMrOk.status());
        verify(connMrOk).rollback();
        verify(connMrOk).close();

        final Connection connMrFail = standardConnection();
        final DataSource dsMrFail = dataSourceOf(connMrFail);
        final SQLException mrRbSql = new SQLException("marked-rb-sql-fail");
        doThrow(mrRbSql).when(connMrFail).rollback();
        final SqlTransaction outerMrFail = JdbcUtil.beginTransaction(dsMrFail);
        final SqlTransaction innerMrFail = JdbcUtil.beginTransaction(dsMrFail);
        innerMrFail.rollback();
        final AssertionError mrLogErrFail = new AssertionError("marked-rollback-log-fail");
        final AtomicInteger mrErrorsFail = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "will be rolled back because it is marked for rollback only", mrErrorsFail, () -> mrLogErrFail, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, outerMrFail::commit);
            assertSame(mrRbSql, thrown.getCause());
            assertTrue(List.of(thrown.getSuppressed()).contains(mrLogErrFail));
            assertTrue(List.of(thrown.getSuppressed()).stream().anyMatch(IllegalStateException.class::isInstance));
        });
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, outerMrFail.status());
        verify(connMrFail).close();

        // 2. Happy-path commit ("has been committed successfully") — alone & alongside commit action Error.
        final Connection connCommitOk = standardConnection();
        final DataSource dsCommitOk = dataSourceOf(connCommitOk);
        final SqlTransaction txCommitOk = JdbcUtil.beginTransaction(dsCommitOk);
        final AtomicBoolean commitActionRan = new AtomicBoolean();
        txCommitOk.context().addCommitAction("k1", () -> commitActionRan.set(true));
        final AssertionError commitLogErr = new AssertionError("commit-success-log-err");
        final AtomicInteger commitLogErrors = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "has been committed successfully", commitLogErrors, () -> commitLogErr,
                () -> assertSame(commitLogErr, assertThrows(AssertionError.class, txCommitOk::commit)));
        assertEquals(1, commitLogErrors.get());
        assertTrue(commitActionRan.get());
        assertEquals(SqlTransaction.Status.COMMITTED, txCommitOk.status());
        verify(connCommitOk).commit();
        verify(connCommitOk).close();

        final Connection connCommitActionErr = standardConnection();
        final DataSource dsCommitActionErr = dataSourceOf(connCommitActionErr);
        final SqlTransaction txCommitActionErr = JdbcUtil.beginTransaction(dsCommitActionErr);
        final AssertionError commitActionError = new AssertionError("commit-action-err");
        final AssertionError commitLogErr2 = new AssertionError("commit-success-log-err-2");
        txCommitActionErr.context().addCommitAction("k2", () -> {
            throw commitActionError;
        });

        withLoggerThrowingErrorOn(SqlTransaction.class, "has been committed successfully", new AtomicInteger(), () -> commitLogErr2, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, txCommitActionErr::commit);
            assertSame(commitActionError, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(commitLogErr2));
        });
        verify(connCommitActionErr).close();

        // 3. runCommitActions warning log Error -> unlogged non-Error action failure attached as suppressed, remaining actions still run.
        final Connection connRunCommit = standardConnection();
        final DataSource dsRunCommit = dataSourceOf(connRunCommit);
        final SqlTransaction txRunCommit = JdbcUtil.beginTransaction(dsRunCommit);
        final RuntimeException commitActionEx = new RuntimeException("commit-action-runtime");
        final AtomicInteger commitActionsCompleted = new AtomicInteger();
        txRunCommit.context().addCommitAction("first", () -> {
            throw commitActionEx;
        });
        txRunCommit.context().addCommitAction("second", commitActionsCompleted::incrementAndGet);
        final AssertionError commitWarnErr = new AssertionError("commit-action-warn-err");
        final AtomicInteger commitWarnCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run an action after the commit", commitWarnCount, () -> commitWarnErr, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, txRunCommit::commit);
            assertSame(commitWarnErr, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(commitActionEx),
                    "unlogged non-Error commit action failure must be suppressed on appender Error");
        });
        assertEquals(1, commitWarnCount.get());
        assertEquals(1, commitActionsCompleted.get());
        assertEquals(SqlTransaction.Status.COMMITTED, txRunCommit.status());
        verify(connRunCommit).close();

        // 4. runRollbackActions warning log Error -> unlogged non-Error action failure attached as suppressed, remaining actions still run.
        final Connection connRunRb = standardConnection();
        final DataSource dsRunRb = dataSourceOf(connRunRb);
        final SqlTransaction txRunRb = JdbcUtil.beginTransaction(dsRunRb);
        final RuntimeException rbActionEx = new RuntimeException("rb-action-runtime");
        final AtomicInteger rbActionsCompleted = new AtomicInteger();
        txRunRb.context().addRollbackAction(rbActionsCompleted::incrementAndGet);
        txRunRb.context().addRollbackAction(() -> {
            throw rbActionEx;
        });
        final AssertionError rbWarnErr = new AssertionError("rb-action-warn-err");
        final AtomicInteger rbWarnCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run a rollback action", rbWarnCount, () -> rbWarnErr, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, txRunRb::rollback);
            assertSame(rbWarnErr, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(rbActionEx), "unlogged non-Error rollback action failure must be suppressed on appender Error");
        });
        assertEquals(1, rbWarnCount.get());
        assertEquals(1, rbActionsCompleted.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, txRunRb.status());
        verify(connRunRb).rollback();
        verify(connRunRb).close();

        // 5. Nested rollback ("Marked nested transaction") — without and with rollback action Error.
        final Connection connNestedRb1 = standardConnection();
        final DataSource dsNestedRb1 = dataSourceOf(connNestedRb1);
        final SqlTransaction outerNestedRb1 = JdbcUtil.beginTransaction(dsNestedRb1);
        final SqlTransaction innerNestedRb1 = JdbcUtil.beginTransaction(dsNestedRb1);
        final AtomicBoolean nestedRbActionRan = new AtomicBoolean();
        outerNestedRb1.context().addRollbackAction(() -> nestedRbActionRan.set(true));
        final AssertionError nestedRbLogErr1 = new AssertionError("nested-rb-log-err-1");
        final AtomicInteger nestedRbLogCount1 = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Marked nested transaction", nestedRbLogCount1, () -> nestedRbLogErr1,
                () -> assertSame(nestedRbLogErr1, assertThrows(AssertionError.class, innerNestedRb1::rollback)));
        assertEquals(1, nestedRbLogCount1.get());
        assertTrue(innerNestedRb1.isCompleted());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outerNestedRb1.status());
        assertEquals(1, outerNestedRb1.context().depth());
        assertTrue(nestedRbActionRan.get());
        outerNestedRb1.close();

        final Connection connNestedRb2 = standardConnection();
        final DataSource dsNestedRb2 = dataSourceOf(connNestedRb2);
        final SqlTransaction outerNestedRb2 = JdbcUtil.beginTransaction(dsNestedRb2);
        final SqlTransaction innerNestedRb2 = JdbcUtil.beginTransaction(dsNestedRb2);
        final AssertionError nestedRbActionErr = new AssertionError("nested-rb-action-err");
        final AssertionError nestedRbLogErr2 = new AssertionError("nested-rb-log-err-2");
        outerNestedRb2.context().addRollbackAction(() -> {
            throw nestedRbActionErr;
        });

        withLoggerThrowingErrorOn(SqlTransaction.class, "Marked nested transaction", new AtomicInteger(), () -> nestedRbLogErr2, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, innerNestedRb2::rollback);
            assertSame(nestedRbActionErr, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(nestedRbLogErr2));
        });
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outerNestedRb2.status());
        outerNestedRb2.close();

        // 6. Participating commit ("Discarded" in discardLocalRollbackActions & "Completed transaction") +
        // participating executeRollback ("Marking..." & "Failed to mark").
        final JdbcDataSource h2Ds = newH2DataSource();
        try (Connection keeper = h2Ds.getConnection()) {
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(h2Ds);
            manager.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
            final TransactionTemplate template = new TransactionTemplate(manager);

            // 6a. Participating commit: both discardLocalRollbackActions warning and "Completed transaction" info throw Error.
            template.executeWithoutResult(status -> {
                final SqlTransaction participating = JdbcUtil.beginTransaction(h2Ds);
                participating.context().addRollbackAction(() -> {
                });
                final AssertionError discardErr = new AssertionError("discard-local-rb-err");
                final AssertionError completedErr = new AssertionError("completed-participating-err");
                final AtomicInteger pCommitCount = new AtomicInteger();

                withLoggerThrowingErrorOn(SqlTransaction.class, "transaction(id=", pCommitCount, () -> pCommitCount.get() == 1 ? discardErr : completedErr,
                        () -> {
                            final AssertionError thrown = assertThrows(AssertionError.class, participating::commit);
                            assertSame(discardErr, thrown);
                            assertTrue(List.of(thrown.getSuppressed()).contains(completedErr));
                        });
                assertEquals(2, pCommitCount.get());
                assertEquals(SqlTransaction.Status.COMMITTED, participating.status());
                assertEquals(0, participating.context().depth());
                assertEquals(0, participating.context().rollbackActionCount());
                assertNull(TransactionContext.getTransaction(h2Ds, CreatedBy.JDBC_UTIL));
            });

            // 6b. Participating commit: only "Completed transaction" throws Error.
            template.executeWithoutResult(status -> {
                final SqlTransaction participating = JdbcUtil.beginTransaction(h2Ds);
                final AssertionError completedOnlyErr = new AssertionError("completed-only-err");
                final AtomicInteger pCommitOnlyCount = new AtomicInteger();

                withLoggerThrowingErrorOn(SqlTransaction.class, "Completed transaction", pCommitOnlyCount, () -> completedOnlyErr,
                        () -> assertSame(completedOnlyErr, assertThrows(AssertionError.class, participating::commit)));
                assertEquals(1, pCommitOnlyCount.get());
                assertEquals(SqlTransaction.Status.COMMITTED, participating.status());
                assertEquals(0, participating.context().depth());
            });

            // 6c. Participating executeRollback ("Marking...") when mark succeeds: Spring tx still marked rollback-only, rollback action still runs.
            final AtomicBoolean pRbActionRan = new AtomicBoolean();
            assertThrows(UnexpectedRollbackException.class, () -> template.executeWithoutResult(status -> {
                final SqlTransaction participating = JdbcUtil.beginTransaction(h2Ds);
                participating.context().addRollbackAction(() -> pRbActionRan.set(true));
                final AssertionError markingErr = new AssertionError("marking-spring-rb-err");
                final AtomicInteger markingCount = new AtomicInteger();

                withLoggerThrowingErrorOn(SqlTransaction.class, "Marking the Spring-managed transaction rollback-only", markingCount, () -> markingErr,
                        () -> assertSame(markingErr, assertThrows(AssertionError.class, participating::rollback)));
                assertEquals(1, markingCount.get());
                assertEquals(SqlTransaction.Status.ROLLED_BACK, participating.status());
                assertTrue(status.isRollbackOnly());
                assertTrue(pRbActionRan.get());
            }));

            // 6d. Participating executeRollback ("Marking..." & "Failed to mark") when mark fails after Spring tx completed.
            final AtomicReference<SqlTransaction> lateParticipating = new AtomicReference<>();
            template.executeWithoutResult(status -> lateParticipating.set(JdbcUtil.beginTransaction(h2Ds)));

            final AssertionError markLogErr = new AssertionError("marking-log-err");
            final AssertionError failMarkLogErr = new AssertionError("failed-to-mark-log-err");
            final AtomicInteger markFailCount = new AtomicInteger();

            withLoggerThrowingErrorOn(SqlTransaction.class, "the Spring-managed transaction rollback-only", markFailCount,
                    () -> markFailCount.get() == 1 ? markLogErr : failMarkLogErr, () -> {
                        final IllegalStateException thrown = assertThrows(IllegalStateException.class, lateParticipating.get()::rollback);
                        assertTrue(List.of(thrown.getSuppressed()).contains(markLogErr));
                        assertTrue(List.of(thrown.getSuppressed()).contains(failMarkLogErr));
                    });
            assertEquals(2, markFailCount.get());
            assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, lateParticipating.get().status());
            assertNull(TransactionContext.getTransaction(h2Ds, CreatedBy.JDBC_UTIL));
        }
    }

    @Test
    void failedIsolationChangeKeepsRestoreActionAndLoggingFailures() throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
        final SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.READ_COMMITTED);
        final SQLException change = new SQLException("change");
        final SQLException restore = new SQLException("restore");
        final IllegalStateException action = new IllegalStateException("action");
        final AssertionError log = new AssertionError("rollback action log");
        doThrow(change).when(conn).setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
        doThrow(restore).doNothing().when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        outer.context().addRollbackAction(() -> {
            throw action;
        });
        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run a rollback action", new AtomicInteger(), () -> log, () -> {
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE));
            assertSame(change, failure.getCause());
            assertEquals(List.of(restore, action, log), List.of(failure.getSuppressed()));
        });
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
        outer.rollback();
        verify(conn).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "was never completed", "Failed to run a rollback action" })
    void failedNestedCommitRetainsLeakAndRollbackActionDiagnostics(final String failingWarning) throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
        final SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.READ_COMMITTED);
        final SqlTransaction nested = JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE);
        final SqlTransaction leaked = JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE);
        final SQLException restore = new SQLException("restore");
        doThrow(restore).doNothing().when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final IllegalStateException undo = new IllegalStateException("undo");
        nested.context().addRollbackAction(() -> {
            throw undo;
        });
        final AssertionError log = new AssertionError(failingWarning);
        withLoggerThrowingErrorOn(SqlTransaction.class, failingWarning, new AtomicInteger(), () -> log, () -> {
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, nested::commit);
            assertSame(restore, failure.getCause());
            assertTrue(List.of(failure.getSuppressed()).contains(undo));
            assertTrue(List.of(failure.getSuppressed()).contains(log));
        });
        assertTrue(leaked.isExitedByEnclosingScope());
        assertFalse(nested.isCompleted());
        nested.rollback();
        outer.rollback();
        verify(conn).close();
    }

    @Test
    void rollbackWithLeakedScopeReportsDiagnosticFailuresInOrder() throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
        final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
        final SqlTransaction leaked = JdbcUtil.beginTransaction(ds);
        final AssertionError leakLog = new AssertionError("leak");
        final AssertionError rollbackLog = new AssertionError("rollback");
        final AtomicInteger errors = new AtomicInteger();
        // Match both "A nested scope of transaction(id=...)" and "Transaction(id=...)".
        withLoggerThrowingErrorOn(SqlTransaction.class, "ransaction(id=", errors, () -> errors.get() == 1 ? leakLog : rollbackLog,
                () -> assertSame(leakLog, assertThrows(AssertionError.class, outer::rollback)));
        assertEquals(2, errors.get());
        assertEquals(List.of(rollbackLog), List.of(leakLog.getSuppressed()));
        assertTrue(leaked.isExitedByEnclosingScope());
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void realCleanupFailureKeepsEarlierAndResetDiagnosticsInOrder() throws SQLException {
        final Connection conn = standardConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(dataSourceOf(conn));
        final SQLException reset = new SQLException("auto-commit");
        final IllegalStateException cleanup = new IllegalStateException("isolation");
        doThrow(reset).when(conn).setAutoCommit(true);
        doThrow(cleanup).when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError committed = new AssertionError("commit log");
        final AssertionError warning = new AssertionError("reset log");
        final AtomicInteger count = new AtomicInteger();
        withLoggerThrowingErrorOn(SqlTransaction.class, "", count, () -> count.get() == 1 ? committed : warning,
                () -> assertSame(cleanup, assertThrows(IllegalStateException.class, tx::commit)));
        assertEquals(List.of(committed), List.of(cleanup.getSuppressed()));
        assertEquals(List.of(warning), List.of(committed.getSuppressed()));
        assertEquals(List.of(reset), List.of(warning.getSuppressed()));
        assertEquals(SqlTransaction.Status.COMMITTED, tx.status());
        verify(conn).close();
    }

    @Test
    void failedCommitKeepsTheLoggingFailureAndOriginalCacheInvalidationFailure() throws SQLException {
        final Connection conn = standardConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(dataSourceOf(conn));
        final SQLException commit = new SQLException("commit");
        final RuntimeException invalidation = new IllegalStateException("cache invalidation");
        final AssertionError diagnostic = new AssertionError("commit action log");
        doThrow(commit).when(conn).commit();
        tx.context().addCommitAction("cache", () -> {
            throw invalidation;
        });

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run an action after the commit", new AtomicInteger(), () -> diagnostic, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, tx::commit);
            assertSame(commit, thrown.getCause());
            assertEquals(List.of(diagnostic), List.of(thrown.getSuppressed()));
            assertEquals(List.of(invalidation), List.of(diagnostic.getSuppressed()));
        });
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void failedRollbackKeepsBothTheFailedUndoAndItsDiagnostic() throws SQLException {
        final Connection conn = standardConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(dataSourceOf(conn));
        final SQLException rollback = new SQLException("rollback");
        final RuntimeException undo = new IllegalStateException("undo");
        final AssertionError diagnostic = new AssertionError("rollback action log");
        doThrow(rollback).when(conn).rollback();
        tx.context().addRollbackAction(() -> {
            throw undo;
        });

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run a rollback action", new AtomicInteger(), () -> diagnostic, () -> {
            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, tx::rollbackIfNotCommitted);
            assertSame(rollback, thrown.getCause());
            assertEquals(List.of(undo, diagnostic), List.of(thrown.getSuppressed()));
        });
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, tx.status());
        verify(conn).close();
    }

    @Test
    void postCommitActionErrorRetainsTheDiagnosticFromConnectionReset() throws SQLException {
        final Connection conn = standardConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(dataSourceOf(conn));
        final AssertionError action = new AssertionError("commit action");
        final AssertionError diagnostic = new AssertionError("auto-commit log");
        final SQLException reset = new SQLException("reset");
        doThrow(reset).when(conn).setAutoCommit(true);
        tx.context().addCommitAction(null, () -> {
            throw action;
        });

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to reset autoCommit", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(action, assertThrows(AssertionError.class, tx::commit)));
        assertEquals(List.of(diagnostic), List.of(action.getSuppressed()));
        assertEquals(List.of(reset), List.of(diagnostic.getSuppressed()));
        assertEquals(SqlTransaction.Status.COMMITTED, tx.status());
        verify(conn).close();
    }

    @Test
    void reusedActionAndResetLoggingErrorDoesNotSuppressItselfThroughCleanup() throws SQLException {
        final Connection conn = standardConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(dataSourceOf(conn));
        final AssertionError shared = new AssertionError("action and logger");
        final SQLException reset = new SQLException("auto-commit");
        final IllegalStateException cleanup = new IllegalStateException("isolation");
        doThrow(reset).when(conn).setAutoCommit(true);
        doThrow(cleanup).when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        tx.context().addCommitAction(null, () -> {
            throw shared;
        });
        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to reset autoCommit", new AtomicInteger(), () -> shared,
                () -> assertSame(shared, assertThrows(AssertionError.class, tx::commit)));
        assertEquals(List.of(reset, cleanup), List.of(shared.getSuppressed()));
        assertEquals(0, cleanup.getSuppressed().length);
        verify(conn).close();
    }

    @Test
    void laterResetWarningCannotAttachThePrimaryToAnEarlierDiagnostic() throws SQLException {
        final Connection conn = standardConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(dataSourceOf(conn));
        final AssertionError primary = new AssertionError("action and isolation logger");
        final AssertionError earlier = new AssertionError("auto-commit logger");
        final SQLException reset = new SQLException("auto-commit");
        final SQLException isolation = new SQLException("isolation");
        doThrow(reset).when(conn).setAutoCommit(true);
        doThrow(isolation).when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        tx.context().addCommitAction(null, () -> {
            throw primary;
        });
        final AtomicInteger count = new AtomicInteger();
        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to reset", count, () -> count.get() == 1 ? earlier : primary,
                () -> assertSame(primary, assertThrows(AssertionError.class, tx::commit)));
        assertEquals(2, count.get());
        assertEquals(List.of(isolation, earlier), List.of(primary.getSuppressed()));
        assertEquals(List.of(reset), List.of(earlier.getSuppressed()));
        verify(conn).close();
    }

    @Test
    void closeWarningRetainsTheDriverFailureAndTheRollbackReason() throws SQLException {
        JdbcUtil.runIgnoringSpringTransaction(() -> {
            for (final boolean leaked : List.of(false, true)) {
                final Connection conn = standardConnection();
                final DataSource ds = dataSourceOf(conn);
                final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
                final SqlTransaction nested = JdbcUtil.beginTransaction(ds);
                if (!leaked) {
                    nested.rollback();
                }
                final SQLException close = new SQLException("close");
                final AssertionError diagnostic = new AssertionError("close logger");
                doThrow(close).when(conn).close();
                withLoggerThrowingErrorOn(JdbcUtil.class, "Failed to close Connection", new AtomicInteger(), () -> diagnostic, () -> {
                    final RollbackOnlyException outcome = assertThrows(RollbackOnlyException.class, outer::commit);
                    assertEquals(List.of(diagnostic), List.of(outcome.getSuppressed()));
                    assertEquals(List.of(close), List.of(diagnostic.getSuppressed()));
                });
                assertEquals(leaked, nested.isExitedByEnclosingScope());
                assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
                verify(conn).rollback();
                verify(conn).close();
            }
        });
    }

    @Test
    void failedRollbackPreservesAbortWarningAndClosesEvenWhenLoggerFails() throws SQLException {
        final Connection conn = standardConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(dataSourceOf(conn));
        final SQLException rollback = new SQLException("rollback");
        final SQLException abort = new SQLException("abort");
        final AssertionError diagnostic = new AssertionError("abort logger");
        doThrow(rollback).when(conn).rollback();
        doThrow(abort).when(conn).abort(any());
        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to abort the connection", new AtomicInteger(), () -> diagnostic, () -> {
            final UncheckedSQLException primary = assertThrows(UncheckedSQLException.class, tx::rollback);
            assertSame(rollback, primary.getCause());
            assertEquals(List.of(diagnostic), List.of(primary.getSuppressed()));
            assertEquals(List.of(abort), List.of(diagnostic.getSuppressed()));
        });
        assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, tx.status());
        verify(conn).close();
    }

    @Test
    void realCloseFailureTakesPrecedenceOverTheAbortDiagnostic() throws SQLException {
        JdbcUtil.runIgnoringSpringTransaction(() -> {
            final Connection conn = standardConnection();
            final SqlTransaction tx = JdbcUtil.beginTransaction(dataSourceOf(conn));
            final SQLException rollback = new SQLException("rollback");
            final AbstractMethodError abort = new AbstractMethodError("old driver");
            final AssertionError diagnostic = new AssertionError("abort logger");
            final AssertionError close = new AssertionError("close");
            doThrow(rollback).when(conn).rollback();
            doThrow(abort).when(conn).abort(any());
            doThrow(close).when(conn).close();
            withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to abort the connection", new AtomicInteger(), () -> diagnostic, () -> {
                final UncheckedSQLException primary = assertThrows(UncheckedSQLException.class, tx::rollback);
                assertSame(rollback, primary.getCause());
                assertEquals(List.of(close), List.of(primary.getSuppressed()));
                assertEquals(List.of(diagnostic), List.of(close.getSuppressed()));
                assertEquals(List.of(abort), List.of(diagnostic.getSuppressed()));
            });
        });
    }

    @Test
    void leakedScopeIsolationRestoreFailureRetainsTheLeakDiagnosticAfterRollback() throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
        final SqlTransaction outer = JdbcUtil.beginTransaction(ds, IsolationLevel.READ_COMMITTED);
        final SqlTransaction inner = JdbcUtil.beginTransaction(ds, IsolationLevel.SERIALIZABLE);
        final IllegalStateException restore = new IllegalStateException("restore");
        final AssertionError diagnostic = new AssertionError("leaked scope log");
        doThrow(restore).doNothing().when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

        withLoggerThrowingErrorOn(SqlTransaction.class, "was never completed", new AtomicInteger(), () -> diagnostic,
                () -> assertSame(restore, assertThrows(IllegalStateException.class, outer::rollbackIfNotCommitted)));
        assertEquals(List.of(diagnostic), List.of(restore.getSuppressed()));
        assertTrue(inner.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void failedCommitPreservesRollbackDiagnosticsAndPendingActionFailures() throws SQLException {
        final Connection conn = standardConnection();
        final SqlTransaction tx = JdbcUtil.beginTransaction(dataSourceOf(conn));
        final SQLException commit = new SQLException("commit");
        doThrow(commit).when(conn).commit();
        final AssertionError action = new AssertionError("commit action");
        tx.context().addCommitAction("cache", () -> {
            throw action;
        });
        final AssertionError rollbackLog = new AssertionError("rollback log");
        withLoggerThrowingErrorOn(SqlTransaction.class, "has been rolled back successfully", new AtomicInteger(), () -> rollbackLog, () -> {
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, tx::commit);
            assertSame(commit, failure.getCause());
            assertEquals(List.of(rollbackLog, action), List.of(failure.getSuppressed()));
        });
        verify(conn).rollback();
        verify(conn).close();
    }

    @Test
    void failedResetWarningsPreserveTheCommitOutcomeAndBothSqlExceptions() throws SQLException {
        for (final boolean leaked : List.of(false, true)) {
            final Connection conn = standardConnection();
            final DataSource ds = dataSourceOf(conn);
            final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
            final SqlTransaction inner = JdbcUtil.beginTransaction(ds);
            if (!leaked) {
                inner.rollback();
            }

            final SQLException autoCommit = new SQLException("auto-commit");
            final SQLException isolation = new SQLException("isolation");
            doThrow(autoCommit).when(conn).setAutoCommit(true);
            doThrow(isolation).when(conn).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            final AssertionError first = new AssertionError("auto-commit log");
            final AssertionError second = new AssertionError("isolation log");
            final AtomicInteger count = new AtomicInteger();
            withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to reset", count, () -> count.get() == 1 ? first : second, () -> {
                final RollbackOnlyException primary = assertThrows(RollbackOnlyException.class, outer::commit);
                assertEquals(List.of(first), List.of(primary.getSuppressed()));
                assertEquals(List.of(autoCommit, second), List.of(first.getSuppressed()));
                assertEquals(List.of(isolation), List.of(second.getSuppressed()));
            });
            assertEquals(2, count.get());
            assertEquals(leaked, inner.isExitedByEnclosingScope());
            assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
            verify(conn).rollback();
            verify(conn).close();
        }
    }

    @Test
    void executeRollbackActionAndCleanupAppenderErrorsKeepSemanticFailuresPrimary() throws SQLException {
        // (a) Appender Error inside executeRollback() during commit() on MARKED_ROLLBACK and leaked outermost scope ->
        // RollbackOnlyException stays primary with appender Error(s) suppressed in chronological order.
        final Connection connMrRbLog = standardConnection();
        final DataSource dsMrRbLog = dataSourceOf(connMrRbLog);
        final SqlTransaction outerMrRbLog = JdbcUtil.beginTransaction(dsMrRbLog);
        final SqlTransaction innerMrRbLog = JdbcUtil.beginTransaction(dsMrRbLog);
        innerMrRbLog.rollback();
        final AssertionError mrWarnErr = new AssertionError("marked-rb-warn-err");
        final AssertionError rbSuccessErr = new AssertionError("rb-success-log-err");
        final AtomicInteger mrRbLogCount = new AtomicInteger();

        // Matches both "will be rolled back because it is marked for rollback only" and "has been rolled back successfully".
        withLoggerThrowingErrorOn(SqlTransaction.class, "rolled back", mrRbLogCount, () -> mrRbLogCount.get() == 1 ? mrWarnErr : rbSuccessErr, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outerMrRbLog::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(mrWarnErr), "RollbackOnlyException must stay primary over appender Errors");
            assertTrue(List.of(mrWarnErr.getSuppressed()).contains(rbSuccessErr),
                    "executeRollback() logFailure must follow earlier commit() logFailure chronologically");
        });
        assertEquals(2, mrRbLogCount.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outerMrRbLog.status());
        verify(connMrRbLog).rollback();
        verify(connMrRbLog).close();

        final Connection connLeakRbLog = standardConnection();
        final DataSource dsLeakRbLog = dataSourceOf(connLeakRbLog);
        final SqlTransaction outerLeakRbLog = JdbcUtil.beginTransaction(dsLeakRbLog);
        final SqlTransaction leakedLeakRbLog = JdbcUtil.beginTransaction(dsLeakRbLog);
        final AssertionError leakRbSuccessErr = new AssertionError("leaked-rb-success-log-err");
        final AtomicInteger leakRbLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "has been rolled back successfully", leakRbLogCount, () -> leakRbSuccessErr, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outerLeakRbLog::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(leakRbSuccessErr),
                    "appender Error inside executeRollback() on leaked outermost commit() must not demote RollbackOnlyException");
        });
        assertEquals(1, leakRbLogCount.get());
        assertTrue(leakedLeakRbLog.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outerLeakRbLog.status());
        verify(connLeakRbLog).rollback();
        verify(connLeakRbLog).close();

        final JdbcDataSource springMrDs = newH2DataSource();
        try (Connection keeper = springMrDs.getConnection()) {
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(springMrDs);
            final TransactionTemplate template = new TransactionTemplate(manager);

            assertThrows(UnexpectedRollbackException.class, () -> template.executeWithoutResult(status -> {
                final SqlTransaction outer = JdbcUtil.beginTransaction(springMrDs);
                final SqlTransaction inner = JdbcUtil.beginTransaction(springMrDs);
                inner.rollback();
                final AssertionError markingErr = new AssertionError("spring-marking-rb-only-err");
                final AtomicInteger count = new AtomicInteger();

                withLoggerThrowingErrorOn(SqlTransaction.class, "Marking the Spring-managed transaction rollback-only", count, () -> markingErr, () -> {
                    final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outer::commit);
                    assertTrue(List.of(thrown.getSuppressed()).contains(markingErr),
                            "appender Error inside participating executeRollback() must not demote RollbackOnlyException");
                });
                assertEquals(1, count.get());
                assertEquals(SqlTransaction.Status.ROLLED_BACK, outer.status());
                assertTrue(status.isRollbackOnly());
            }));
        }

        // (b1) Appender Error during runRollbackActions in exitLeakedScopesAbove -> RollbackOnlyException stays primary.
        final Connection connLeakActionLog = standardConnection();
        final DataSource dsLeakActionLog = dataSourceOf(connLeakActionLog);
        final SqlTransaction outerLeakActionLog = JdbcUtil.beginTransaction(dsLeakActionLog);
        final SqlTransaction leakedActionScope = JdbcUtil.beginTransaction(dsLeakActionLog);
        final RuntimeException leakedRbActionEx = new RuntimeException("leaked-rb-action-ex");
        outerLeakActionLog.context().addRollbackAction(() -> {
            throw leakedRbActionEx;
        });
        final AssertionError leakedRbActionWarnErr = new AssertionError("leaked-rb-action-warn-err");
        final AtomicInteger leakedRbActionLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run a rollback action", leakedRbActionLogCount, () -> leakedRbActionWarnErr, () -> {
            final RollbackOnlyException thrown = assertThrows(RollbackOnlyException.class, outerLeakActionLog::commit);
            assertTrue(List.of(thrown.getSuppressed()).contains(leakedRbActionWarnErr),
                    "appender Error during runRollbackActions in exitLeakedScopesAbove must not demote RollbackOnlyException");
            assertTrue(List.of(leakedRbActionWarnErr.getSuppressed()).contains(leakedRbActionEx),
                    "unlogged non-Error rollback action failure must be suppressed on appender Error");
        });
        assertEquals(1, leakedRbActionLogCount.get());
        assertTrue(leakedActionScope.isExitedByEnclosingScope());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, outerLeakActionLog.status());
        verify(connLeakActionLog).rollback();
        verify(connLeakActionLog).close();

        // (b2) Appender Error on first rollback action (non-Error) before a second action throwing a real Error ->
        // real action Error stays primary without any suppression cycle.
        final Connection connRbRealErr = standardConnection();
        final DataSource dsRbRealErr = dataSourceOf(connRbRealErr);
        final SqlTransaction txRbRealErr = JdbcUtil.beginTransaction(dsRbRealErr);
        final RuntimeException rbFirstEx = new RuntimeException("rb-action-first-ex");
        final AssertionError rbSecondRealErr = new AssertionError("rb-action-second-real-err");
        final AssertionError rbLogErr1 = new AssertionError("rb-action-log-err-1");
        final AssertionError rbLogErr2 = new AssertionError("rb-action-log-err-2");
        // RollbackActionLog runs newest-first: register real Error first (runs 2nd), RuntimeException second (runs 1st).
        txRbRealErr.context().addRollbackAction(() -> {
            throw rbSecondRealErr;
        });
        txRbRealErr.context().addRollbackAction(() -> {
            throw rbFirstEx;
        });
        final AtomicInteger rbRealErrLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run a rollback action", rbRealErrLogCount,
                () -> rbRealErrLogCount.get() == 1 ? rbLogErr1 : rbLogErr2, () -> {
                    final AssertionError thrown = assertThrows(AssertionError.class, txRbRealErr::rollback);
                    assertSame(rbSecondRealErr, thrown, "real rollback action Error must stay primary over earlier appender Error");
                    assertTrue(List.of(thrown.getSuppressed()).contains(rbLogErr1));
                    assertTrue(List.of(rbLogErr1.getSuppressed()).contains(rbFirstEx));
                    assertTrue(List.of(rbLogErr1.getSuppressed()).contains(rbLogErr2));
                    assertFalse(List.of(rbLogErr2.getSuppressed()).contains(rbSecondRealErr));
                });
        assertEquals(2, rbRealErrLogCount.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, txRbRealErr.status());
        verify(connRbRealErr).rollback();
        verify(connRbRealErr).close();

        // (b3) Appender Error on first commit action (non-Error) before a second action throwing a real Error ->
        // real commit action Error stays primary.
        final Connection connCommitRealErr = standardConnection();
        final DataSource dsCommitRealErr = dataSourceOf(connCommitRealErr);
        final SqlTransaction txCommitRealErr = JdbcUtil.beginTransaction(dsCommitRealErr);
        final RuntimeException commitFirstEx = new RuntimeException("commit-action-first-ex");
        final AssertionError commitSecondRealErr = new AssertionError("commit-action-second-real-err");
        final AssertionError commitActionWarnErr = new AssertionError("commit-action-warn-err-first");
        // Commit actions run in registration order: RuntimeException 1st, real Error 2nd.
        txCommitRealErr.context().addCommitAction("first", () -> {
            throw commitFirstEx;
        });
        txCommitRealErr.context().addCommitAction("second", () -> {
            throw commitSecondRealErr;
        });
        final AtomicInteger commitRealErrLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to run an action after the commit", commitRealErrLogCount, () -> commitActionWarnErr, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, txCommitRealErr::commit);
            assertSame(commitSecondRealErr, thrown, "real commit action Error must stay primary over earlier appender Error");
            assertTrue(List.of(thrown.getSuppressed()).contains(commitActionWarnErr));
            assertTrue(List.of(commitActionWarnErr.getSuppressed()).contains(commitFirstEx));
        });
        assertEquals(1, commitRealErrLogCount.get());
        assertEquals(SqlTransaction.Status.COMMITTED, txCommitRealErr.status());
        verify(connCommitRealErr).commit();
        verify(connCommitRealErr).close();

        // (c1) Connection cleanup failure in complete(...) stays primary over earlier appender logFailure during commit().
        final Connection connCommitCleanup = standardConnection();
        final DataSource dsCommitCleanup = dataSourceOf(connCommitCleanup);
        final IllegalStateException commitCleanupFail = new IllegalStateException("commit-cleanup-fail");
        doThrow(commitCleanupFail).when(connCommitCleanup).setAutoCommit(true);
        final SqlTransaction txCommitCleanup = JdbcUtil.beginTransaction(dsCommitCleanup);
        final AssertionError commitSuccessLogErr = new AssertionError("commit-success-log-before-cleanup");
        final AtomicInteger commitCleanupLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "has been committed successfully", commitCleanupLogCount, () -> commitSuccessLogErr, () -> {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, txCommitCleanup::commit);
            assertSame(commitCleanupFail, thrown, "connection cleanup failure in commit() must stay primary over appender Error");
            assertTrue(List.of(thrown.getSuppressed()).contains(commitSuccessLogErr));
        });
        assertEquals(1, commitCleanupLogCount.get());
        assertEquals(SqlTransaction.Status.COMMITTED, txCommitCleanup.status());
        verify(connCommitCleanup).commit();
        verify(connCommitCleanup).close();

        // (c2) Connection cleanup failure in complete(...) stays primary over earlier appender logFailure during executeRollback().
        final Connection connRbCleanup = standardConnection();
        final DataSource dsRbCleanup = dataSourceOf(connRbCleanup);
        final IllegalStateException rbCleanupFail = new IllegalStateException("rollback-cleanup-fail");
        doThrow(rbCleanupFail).when(connRbCleanup).setAutoCommit(true);
        final SqlTransaction txRbCleanup = JdbcUtil.beginTransaction(dsRbCleanup);
        final AssertionError rbSuccessCleanupLogErr = new AssertionError("rb-success-log-before-cleanup");
        final AtomicInteger rbCleanupLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "has been rolled back successfully", rbCleanupLogCount, () -> rbSuccessCleanupLogErr, () -> {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, txRbCleanup::rollback);
            assertSame(rbCleanupFail, thrown, "connection cleanup failure in executeRollback() must stay primary over appender Error");
            assertTrue(List.of(thrown.getSuppressed()).contains(rbSuccessCleanupLogErr));
        });
        assertEquals(1, rbCleanupLogCount.get());
        assertEquals(SqlTransaction.Status.ROLLED_BACK, txRbCleanup.status());
        verify(connRbCleanup).rollback();
        verify(connRbCleanup).close();

        // (c3) Participating commit() and executeRollback(): connection release failure stays primary over appender logFailure.
        final Connection pConnCommit = mock(Connection.class);
        when(pConnCommit.getAutoCommit()).thenReturn(false);
        final DataSource pDsCommit = dataSourceOf(pConnCommit);
        final IllegalStateException springCommitReleaseFail = new IllegalStateException("spring-commit-release-fail");
        final ConnectionHolder failingCommitHolder = new ConnectionHolder(pConnCommit) {
            {
                setTransactionActive(true);
            }

            @Override
            public void released() {
                throw springCommitReleaseFail;
            }
        };
        final SpringTransactionOwners.Owner ownerCommit = SpringTransactionOwners.began(new Object(), failingCommitHolder, () -> false, "tx-commit-cleanup");
        TransactionSynchronizationManager.bindResource(pDsCommit, failingCommitHolder);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            final SqlTransaction participating = JdbcUtil.beginTransaction(pDsCommit);
            assertTrue(participating.context().isSpringParticipating());
            TransactionSynchronizationManager.unbindResource(pDsCommit);
            final AssertionError completedLogErr = new AssertionError("spring-completed-log-before-release");

            withLoggerThrowingErrorOn(SqlTransaction.class, "Completed transaction", new AtomicInteger(), () -> completedLogErr, () -> {
                final IllegalStateException thrown = assertThrows(IllegalStateException.class, participating::commit);
                assertSame(springCommitReleaseFail, thrown, "participating commit() release failure must stay primary over appender Error");
                assertTrue(List.of(thrown.getSuppressed()).contains(completedLogErr));
            });
            assertEquals(SqlTransaction.Status.COMMITTED, participating.status());
        } finally {
            ownerCommit.completed();
            TransactionSynchronizationManager.unbindResourceIfPossible(pDsCommit);
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        final Connection pConnRb = mock(Connection.class);
        when(pConnRb.getAutoCommit()).thenReturn(false);
        final DataSource pDsRb = dataSourceOf(pConnRb);
        final IllegalStateException springRbReleaseFail = new IllegalStateException("spring-rb-release-fail");
        final ConnectionHolder failingRbHolder = new ConnectionHolder(pConnRb) {
            {
                setTransactionActive(true);
            }

            @Override
            public void released() {
                throw springRbReleaseFail;
            }
        };
        final SpringTransactionOwners.Owner ownerRb = SpringTransactionOwners.began(new Object(), failingRbHolder, () -> false, "tx-rb-cleanup");
        TransactionSynchronizationManager.bindResource(pDsRb, failingRbHolder);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            final SqlTransaction participating = JdbcUtil.beginTransaction(pDsRb);
            assertTrue(participating.context().isSpringParticipating());
            TransactionSynchronizationManager.unbindResource(pDsRb);
            final AssertionError markingLogErr = new AssertionError("spring-marking-log-before-release");

            withLoggerThrowingErrorOn(SqlTransaction.class, "Marking the Spring-managed transaction rollback-only", new AtomicInteger(), () -> markingLogErr,
                    () -> {
                        final IllegalStateException thrown = assertThrows(IllegalStateException.class, participating::rollback);
                        assertSame(springRbReleaseFail, thrown, "participating executeRollback() release failure must stay primary over appender Error");
                        assertTrue(List.of(thrown.getSuppressed()).contains(markingLogErr));
                    });
            assertEquals(SqlTransaction.Status.ROLLED_BACK, participating.status());
            assertTrue(failingRbHolder.isRollbackOnly());
        } finally {
            ownerRb.completed();
            TransactionSynchronizationManager.unbindResourceIfPossible(pDsRb);
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        // (d) exitScope(scope, true) preserves unlogged SQLException on appender Error without creating a cycle for non-SQLException.
        final Connection connIsoSql = standardConnection();
        final DataSource dsIsoSql = dataSourceOf(connIsoSql);
        final SqlTransaction outerIsoSql = JdbcUtil.beginTransaction(dsIsoSql, IsolationLevel.READ_COMMITTED);
        final SqlTransaction innerIsoSql = JdbcUtil.beginTransaction(dsIsoSql, IsolationLevel.SERIALIZABLE);
        final SQLException isoSqlEx = new SQLException("forced-exit-iso-sql");
        doThrow(isoSqlEx).when(connIsoSql).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError isoSqlWarnErr = new AssertionError("forced-exit-iso-warn-err");
        final AtomicInteger isoSqlLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to restore isolation level", isoSqlLogCount, () -> isoSqlWarnErr, () -> {
            final AssertionError thrown = assertThrows(AssertionError.class, innerIsoSql::rollback);
            assertSame(isoSqlWarnErr, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(isoSqlEx), "unlogged SQLException from forced exitScope must be suppressed on appender Error");
        });
        assertEquals(1, isoSqlLogCount.get());
        assertTrue(innerIsoSql.isCompleted());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outerIsoSql.status());
        doNothing().when(connIsoSql).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        outerIsoSql.close();

        final Connection connIsoRt = standardConnection();
        final DataSource dsIsoRt = dataSourceOf(connIsoRt);
        final SqlTransaction outerIsoRt = JdbcUtil.beginTransaction(dsIsoRt, IsolationLevel.READ_COMMITTED);
        final SqlTransaction innerIsoRt = JdbcUtil.beginTransaction(dsIsoRt, IsolationLevel.SERIALIZABLE);
        final RuntimeException isoRtEx = new RuntimeException("forced-exit-iso-runtime");
        doThrow(isoRtEx).when(connIsoRt).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        final AssertionError isoRtWarnErr = new AssertionError("forced-exit-iso-rt-warn-err");
        final AtomicInteger isoRtLogCount = new AtomicInteger();

        withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to restore isolation level", isoRtLogCount, () -> isoRtWarnErr, () -> {
            final RuntimeException thrown = assertThrows(RuntimeException.class, innerIsoRt::rollback);
            assertSame(isoRtEx, thrown);
            assertTrue(List.of(thrown.getSuppressed()).contains(isoRtWarnErr));
            assertFalse(List.of(isoRtWarnErr.getSuppressed()).contains(isoRtEx),
                    "non-SQLException forced exit failure must not be attached back onto warnLogError");
        });
        assertEquals(1, isoRtLogCount.get());
        assertTrue(innerIsoRt.isCompleted());
        assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outerIsoRt.status());
        doNothing().when(connIsoRt).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        outerIsoRt.close();
    }

    // ---- Spring local binding, proxy/alias isolation, and synchronized connection protection ----

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anotherSourceCanShareAnyLayerOfTheCapturedBinding(final boolean alias) throws SQLException {
        final BindingFixture f = new BindingFixture();
        final DataSource source = alias ? new SpringAlias(f.outer) : f.outer;
        final TransactionContext context = f.capture(source);
        final ConnectionHolder replacement = new ConnectionHolder(f.connection);
        TransactionSynchronizationManager.bindResource(f.middle, replacement);
        try {
            for (final ConnectionHolder held : new ConnectionHolder[] { f.outerHolder, f.middleHolder, f.targetHolder }) {
                assertTrue(context.sharesLocalSpringResource(f.other, held, null));
                assertTrue(context.sharesLocalSpringResource(f.other, null, held));
            }
            assertFalse(context.sharesLocalSpringResource(source, f.outerHolder, f.targetHolder));
            assertFalse(context.sharesLocalSpringResource(f.other, replacement, replacement));
        } finally {
            TransactionSynchronizationManager.unbindResource(f.middle);
        }
    }

    @Test
    void retargetedProxiesCannotIntroduceHoldersOrTrapTheLookupInACycle() throws SQLException {
        final BindingFixture f = new BindingFixture();
        final TransactionContext context = f.capture(f.outer);
        final ConnectionHolder unrelated = new ConnectionHolder(f.connection);
        final TransactionAwareDataSourceProxy added = new TransactionAwareDataSourceProxy(f.middle);
        f.middle.setTargetDataSource(added);
        assertFalse(context.sharesLocalSpringResource(f.other, unrelated, null));
        f.middle.setTargetDataSource(f.outer);
        assertFalse(context.sharesLocalSpringResource(f.other, unrelated, null));
        f.middle.setTargetDataSource(null);
        assertFalse(context.sharesLocalSpringResource(f.other, unrelated, null));
    }

    @Test
    void missingProxySupportAfterCaptureDoesNotMaskAnExactHolderMatch() throws SQLException {
        final BindingFixture f = new BindingFixture();
        final TransactionContext context = f.capture(f.outer);
        f.middle.setTargetDataSource(new TransactionAwareDataSourceProxy(f.target) {
            @Override
            public DataSource getTargetDataSource() {
                throw new NoClassDefFoundError("optional adapter");
            }
        });
        assertTrue(context.sharesLocalSpringResource(f.other, f.middleHolder, null));
        assertFalse(context.sharesLocalSpringResource(f.other, new ConnectionHolder(f.connection), null));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedStartPreservesASecondaryFailureFromTheSynchronizedHolder(final boolean proxy) throws SQLException {
        final DataSource target = mock(DataSource.class);
        final DataSource source = proxy ? new TransactionAwareDataSourceProxy(target) : target;
        final Connection connection = mock(Connection.class);
        final SQLException setup = new SQLException("cannot read settings");
        final IllegalStateException cleanup = new IllegalStateException("holder release");
        when(connection.getAutoCommit()).thenThrow(setup);
        final ConnectionHolder holder = new ConnectionHolder(connection) {
            @Override
            public void released() {
                super.released();
                throw cleanup;
            }
        };

        TransactionSynchronizationManager.bindResource(source, holder);
        try {
            final var failure = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(source));
            assertSame(setup, failure.getCause());
            assertEquals(List.of(cleanup), List.of(failure.getSuppressed()));
            assertFalse(holder.isOpen());
            assertTrue(JdbcUtil.isSpringTransactionalUsed(source));
            assertNull(CreatedBy.JDBC_UTIL.current(source));
            verify(connection, never()).close();
        } finally {
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @Test
    void aProxyWithItsOwnHolderLeavesAnUnboundTargetIndependent() throws SQLException {
        final DataSource target = mock(DataSource.class);
        final DataSource source = new TransactionAwareDataSourceProxy(target);
        final Connection own = mock(Connection.class);
        final Connection other = mock(Connection.class);
        when(own.getAutoCommit()).thenReturn(true);
        when(target.getConnection()).thenReturn(other);
        final ConnectionHolder holder = new ConnectionHolder(own);
        TransactionSynchronizationManager.bindResource(source, holder);
        try (var local = JdbcUtil.beginTransaction(source)) {
            assertSame(own, local.connection());
            assertTrue(JdbcUtil.isSpringTransactionalUsed(target));
            try (var independent = JdbcUtil.beginTransaction(target)) {
                assertSame(other, independent.connection());
                independent.commit();
            }
            local.rollback();
        } finally {
            TransactionSynchronizationManager.unbindResource(source);
        }
        verify(own).rollback();
        verify(own, never()).close();
        verify(other).commit();
        verify(other).close();
        assertFalse(holder.isOpen());
    }

    @Test
    void aProxyWithItsOwnHolderIsolatesInfrastructureProxyAlias() throws SQLException {
        final DataSource target = mock(DataSource.class);
        final DataSource proxy = new TransactionAwareDataSourceProxy(target);
        final DataSource alias = (DataSource) Proxy.newProxyInstance(InfrastructureProxy.class.getClassLoader(),
                new Class<?>[] { DataSource.class, InfrastructureProxy.class }, (p, method, args) -> {
                    if (method.getName().equals("getWrappedObject")) {
                        return proxy;
                    }
                    if (method.getName().equals("getConnection")) {
                        throw new AssertionError("dataSourceOutsideSpringTransaction must unwrap alias -> proxy -> target");
                    }
                    return method.invoke(proxy, args);
                });
        final Connection own = mock(Connection.class);
        final Connection other = mock(Connection.class);
        when(own.getAutoCommit()).thenReturn(true);
        when(other.getAutoCommit()).thenReturn(true);
        when(target.getConnection()).thenReturn(other);

        final ConnectionHolder holder = new ConnectionHolder(own);
        TransactionSynchronizationManager.bindResource(proxy, holder);
        try (var local = JdbcUtil.beginTransaction(proxy)) {
            assertSame(own, local.connection());
            assertFalse(JdbcUtil.isSpringTransactionalUsed(alias), "alias resolving to proxy's direct holder must not reuse local's connection via Spring");
            try (var independent = JdbcUtil.beginTransaction(alias)) {
                assertSame(other, independent.connection());
                independent.commit();
            }
            local.rollbackIfNotCommitted();
        } finally {
            TransactionSynchronizationManager.unbindResource(proxy);
        }
        verify(own).rollback();
        verify(own, never()).close();
        verify(other).commit();
        verify(other).close();
    }

    @Test
    void aProxyWithItsOwnHolderIsolatesEqualWrapperAlias() throws SQLException {
        final DataSource target = mock(DataSource.class);
        final Connection own = mock(Connection.class);
        final Connection other = mock(Connection.class);
        when(own.getAutoCommit()).thenReturn(true);
        when(other.getAutoCommit()).thenReturn(true);
        when(target.getConnection()).thenReturn(other);

        final class EqualProxy extends TransactionAwareDataSourceProxy {
            EqualProxy(final DataSource delegate) {
                super(delegate);
            }

            @Override
            public boolean equals(final Object obj) {
                return obj instanceof EqualProxy;
            }

            @Override
            public int hashCode() {
                return 42;
            }
        }
        final DataSource proxy = new EqualProxy(target);
        final DataSource alias = new EqualProxy(target);

        final ConnectionHolder holder = new ConnectionHolder(own);
        TransactionSynchronizationManager.bindResource(proxy, holder);
        try (var local = JdbcUtil.beginTransaction(proxy)) {
            assertSame(own, local.connection());
            assertFalse(JdbcUtil.isSpringTransactionalUsed(alias), "equal wrapper resolving to proxy's direct holder must not share local's connection");
            try (var independent = JdbcUtil.beginTransaction(alias)) {
                assertSame(other, independent.connection());
                independent.commit();
            }
            local.rollbackIfNotCommitted();
        } finally {
            TransactionSynchronizationManager.unbindResource(proxy);
        }
        verify(own).rollback();
        verify(own, never()).close();
        verify(other).commit();
        verify(other).close();
    }

    @Test
    void localSynchronizedTransactionKeepsSpringEnabledForAnotherDataSource() {
        final JdbcDataSource first = new JdbcDataSource();
        first.setURL("jdbc:h2:mem:local_" + System.nanoTime());
        final JdbcDataSource other = new JdbcDataSource();
        other.setURL("jdbc:h2:mem:unrelated_" + System.nanoTime());
        final TransactionTemplate supports = new TransactionTemplate(new DataSourceTransactionManager(first));
        supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);

        supports.executeWithoutResult(status -> {
            try (var local = JdbcUtil.beginTransaction(first)) {
                assertFalse(TransactionSynchronizationManager.hasResource(other));
                final Connection connection = JdbcUtil.getConnection(other);
                try {
                    assertNotSame(local.connection(), connection);
                    assertSame(connection, ((ConnectionHolder) TransactionSynchronizationManager.getResource(other)).getConnection());
                } finally {
                    JdbcUtil.releaseConnection(connection, other);
                }
                local.commit();
            }
        });
        assertFalse(TransactionSynchronizationManager.hasResource(first));
        assertFalse(TransactionSynchronizationManager.hasResource(other));
    }

    @ParameterizedTest
    @CsvSource({ "'Started transaction',false", "'Started transaction',true", "'Entered transaction scope',false", "'Entered transaction scope',true",
            "'Created new SqlTransaction',false", "'Created new SqlTransaction',true" })
    void callbacksDuringSetupDoNotWriteIntoAnUnpublishedLocalTransaction(final String phase, final boolean proxy) throws SQLException {
        final JdbcDataSource target = new JdbcDataSource();
        target.setURL("jdbc:h2:mem:starting_" + System.nanoTime());
        final DataSource source = proxy ? new TransactionAwareDataSourceProxy(target) : target;
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(target);
        SpringTransactionTracker.register(manager);
        final TransactionTemplate supports = new TransactionTemplate(manager);
        supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);
        try (Connection observer = target.getConnection()) {
            JdbcUtil.executeUpdate(observer, "CREATE TABLE items (id INT PRIMARY KEY)");
            supports.executeWithoutResult(status -> {
                final AtomicInteger calls = new AtomicInteger();
                FailingLogAppender.withAppender(phase.startsWith("Created") ? JdbcUtil.class : SqlTransaction.class, phase, calls, () -> {
                    try {
                        JdbcUtil.executeUpdate(target, "INSERT INTO items VALUES (2)");
                    } catch (final SQLException e) {
                        throw new AssertionError(e);
                    }
                }, () -> {
                    try (var outer = JdbcUtil.beginTransaction(source)) {
                        JdbcUtil.executeUpdate(outer.connection(), "INSERT INTO items VALUES (1)");
                    } catch (final SQLException e) {
                        throw new AssertionError(e);
                    }
                });
                assertEquals(1, calls.get());
                assertEquals(List.of(2), readIds(observer));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(source));
            });
            assertEquals(List.of(2), readIds(observer));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "Started transaction", "Entered transaction scope", "Created new SqlTransaction" })
    void aFailedStartReturnsTheSynchronizedConnectionAndRestoresItsSettings(final String phase) throws SQLException {
        final JdbcDataSource target = new JdbcDataSource();
        target.setURL("jdbc:h2:mem:start_failure_" + System.nanoTime());
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(target);
        SpringTransactionTracker.register(manager);
        final TransactionTemplate supports = new TransactionTemplate(manager);
        supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);
        supports.executeWithoutResult(status -> {
            final Connection original = JdbcUtil.getConnection(target);
            try {
                final AssertionError failure = new AssertionError("startup");
                withLoggerThrowingErrorOn(phase.startsWith("Created") ? JdbcUtil.class : SqlTransaction.class, phase, new AtomicInteger(), () -> failure,
                        () -> assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.beginTransaction(target, IsolationLevel.SERIALIZABLE))));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(target));
                assertNull(CreatedBy.JDBC_UTIL.current(target));
                assertTrue(original.getAutoCommit());
                assertEquals(Connection.TRANSACTION_READ_COMMITTED, original.getTransactionIsolation());
                try (var retry = JdbcUtil.beginTransaction(target)) {
                    assertSame(original, retry.connection());
                    retry.commit();
                }
            } catch (final SQLException e) {
                throw new AssertionError(e);
            } finally {
                JdbcUtil.releaseConnection(original, target);
            }
        });
        assertFalse(TransactionSynchronizationManager.hasResource(target));
    }

    @ParameterizedTest
    @CsvSource({ "commit,false", "rollback,false", "reset,false", "marked,false", "afterCommit,false", "afterRollback,false", "commit,true", "rollback,true",
            "reset,true", "marked,true", "afterCommit,true", "afterRollback,true", "failedCommit,false", "failedCommit,true" })
    void aLocalCompletionCallbackCannotReuseItsSpringSynchronizedConnection(final String phase, final boolean proxy) throws SQLException {
        final JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:completion_" + System.nanoTime());
        final AtomicInteger connections = new AtomicInteger();
        final AtomicReference<Runnable> driverCallback = new AtomicReference<>();
        final boolean commit = phase.equals("commit") || phase.equals("reset") || phase.equals("afterCommit");
        final boolean failedCommit = phase.equals("failedCommit");
        final String methodName = phase.equals("reset") ? "setAutoCommit" : commit || failedCommit ? "commit" : "rollback";
        final SQLException failure = new SQLException("commit failure");
        final DataSource target = callbackSource(db, methodName, driverCallback, connections, failedCommit ? failure : null);
        final DataSource source = proxy ? new TransactionAwareDataSourceProxy(target) : target;
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(target);
        SpringTransactionTracker.register(manager);
        final TransactionTemplate supports = new TransactionTemplate(manager);
        supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);
        try (Connection observer = db.getConnection()) {
            JdbcUtil.executeUpdate(observer, "CREATE TABLE items (id INT PRIMARY KEY)");
            supports.executeWithoutResult(status -> {
                final Runnable callback = () -> {
                    try (var separate = JdbcUtil.beginTransaction(target)) {
                        JdbcUtil.executeUpdate(separate.connection(), "INSERT INTO items VALUES (2)");
                        if (!commit) {
                            separate.commit();
                        }
                    } catch (final SQLException e) {
                        throw new AssertionError(e);
                    }
                };
                try (var outer = JdbcUtil.beginTransaction(source)) {
                    JdbcUtil.executeUpdate(outer.connection(), "INSERT INTO items VALUES (1)");
                    if (phase.equals("afterCommit")) {
                        outer.context().addCommitAction(null, callback);
                    } else if (phase.equals("afterRollback")) {
                        outer.context().addRollbackAction(callback);
                    } else {
                        driverCallback.set(callback);
                    }
                    if (phase.equals("marked")) {
                        JdbcUtil.beginTransaction(source).close();
                        assertThrows(RollbackOnlyException.class, outer::commit);
                    } else if (failedCommit) {
                        assertSame(failure, assertThrows(UncheckedSQLException.class, outer::commit).getCause());
                    } else if (commit) {
                        outer.commit();
                    } else {
                        outer.rollback();
                    }
                    assertEquals(commit ? SqlTransaction.Status.COMMITTED : SqlTransaction.Status.ROLLED_BACK, outer.status());
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
                assertEquals(List.of(commit ? 1 : 2), readIds(observer));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(source));
                final Connection reused = JdbcUtil.getConnection(target);
                JdbcUtil.releaseConnection(reused, target);
                assertEquals(2, connections.get(), "The original connection must be available again after completion");
            });
            assertEquals(List.of(commit ? 1 : 2), readIds(observer));
            assertFalse(TransactionSynchronizationManager.hasResource(target));
        }
    }

    @ParameterizedTest
    @CsvSource({ "proxy,false", "proxy,true", "alias,false", "alias,true", "both,false", "both,true" })
    void separateLocalTransactionsDoNotShareOneSpringSynchronizedConnection(final String wrapper, final boolean reversed) throws SQLException {
        final JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:active_alias_" + System.nanoTime());
        final DataSource alias = switch (wrapper) {
            case "alias" -> new SpringAlias(db);
            case "proxy" -> new TransactionAwareDataSourceProxy(db);
            default -> new SpringAlias(new TransactionAwareDataSourceProxy(db));
        };
        final DataSource first = reversed ? alias : db;
        final DataSource second = reversed ? db : alias;
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(db);
        SpringTransactionTracker.register(manager);
        final TransactionTemplate supports = new TransactionTemplate(manager);
        supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);
        try (Connection observer = db.getConnection()) {
            JdbcUtil.executeUpdate(observer, "CREATE TABLE items (id INT PRIMARY KEY)");
            supports.executeWithoutResult(status -> {
                final Connection earlier = JdbcUtil.getConnection(second);
                try (var outer = JdbcUtil.beginTransaction(first)) {
                    JdbcUtil.releaseConnection(earlier, second);
                    JdbcUtil.executeUpdate(first, "INSERT INTO items VALUES (1)");
                    try (var nested = JdbcUtil.beginTransaction(first)) {
                        assertSame(outer.connection(), nested.connection());
                        nested.commit();
                    }
                    JdbcUtil.executeUpdate(second, "INSERT INTO items VALUES (2)");
                    try (var independent = JdbcUtil.beginTransaction(second)) {
                        JdbcUtil.executeUpdate(second, "INSERT INTO items VALUES (3)");
                        independent.commit();
                    }
                    try (var independent = JdbcUtil.beginTransaction(second)) {
                        JdbcUtil.executeUpdate(second, "INSERT INTO items VALUES (4)");
                        independent.rollback();
                    }
                    assertEquals(List.of(2, 3), readIds(observer));
                    outer.rollback();
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
                final Connection resumed = JdbcUtil.getConnection(second);
                try {
                    assertSame(earlier, resumed);
                    assertTrue(resumed.getAutoCommit());
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                } finally {
                    JdbcUtil.releaseConnection(resumed, second);
                }
            });
            assertEquals(List.of(2, 3), readIds(observer));
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                try (var outer = JdbcUtil.beginTransaction(first);
                     var participant = JdbcUtil.beginTransaction(second)) {
                    assertTrue(outer.context().isSpringParticipating());
                    assertTrue(participant.context().isSpringParticipating());
                    JdbcUtil.executeUpdate(first, "INSERT INTO items VALUES (5)");
                    JdbcUtil.executeUpdate(second, "INSERT INTO items VALUES (6)");
                    participant.commit();
                    outer.commit();
                    status.setRollbackOnly();
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
            });
            assertEquals(List.of(2, 3), readIds(observer));
        }
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void aCommitCallbackCannotRollBackTheSameSpringHolderThroughAnotherKey(final boolean outerAlias, final boolean transactionAware) throws SQLException {
        final JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:alias_" + System.nanoTime());
        final AtomicReference<Runnable> callback = new AtomicReference<>();
        final DataSource target = callbackSource(db, "commit", callback, new AtomicInteger(), null);
        final DataSource alias = new SpringAlias(transactionAware ? new TransactionAwareDataSourceProxy(target) : target);
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(target);
        SpringTransactionTracker.register(manager);
        final TransactionTemplate supports = new TransactionTemplate(manager);
        supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);
        try (Connection observer = db.getConnection()) {
            JdbcUtil.executeUpdate(observer, "CREATE TABLE items (id INT PRIMARY KEY)");
            supports.executeWithoutResult(status -> {
                try (var outer = JdbcUtil.beginTransaction(outerAlias ? alias : target)) {
                    JdbcUtil.executeUpdate(outer.connection(), "INSERT INTO items VALUES (1)");
                    callback.set(() -> JdbcUtil.beginTransaction(outerAlias ? target : alias).rollback());
                    outer.commit();
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
                assertEquals(List.of(1), readIds(observer));
            });
        }
    }

    @ParameterizedTest
    @CsvSource({ "getAutoCommit,false", "getTransactionIsolation,false", "getAutoCommit,true", "getTransactionIsolation,true" })
    void readingTheOriginalSettingsAlreadyProtectsTheSynchronizedConnection(final String method, final boolean proxy) {
        final JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:original_" + System.nanoTime());
        final AtomicReference<Runnable> callback = new AtomicReference<>();
        final DataSource target = callbackSource(db, method, callback, new AtomicInteger(), null);
        final DataSource source = proxy ? new TransactionAwareDataSourceProxy(target) : target;
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(target);
        SpringTransactionTracker.register(manager);
        final TransactionTemplate supports = new TransactionTemplate(manager);
        supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);
        supports.executeWithoutResult(status -> {
            final AtomicReference<Connection> separate = new AtomicReference<>();
            callback.set(() -> {
                try (var local = JdbcUtil.beginTransaction(target)) {
                    separate.set(local.connection());
                }
            });
            try (var outer = JdbcUtil.beginTransaction(source)) {
                assertNull(callback.get());
                final Connection original = JdbcUtil.getConnection(target);
                try {
                    assertNotSame(original, separate.get());
                } finally {
                    JdbcUtil.releaseConnection(original, target);
                }
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = { "direct", "proxy", "alias" })
    void aCommitCallbackCanStillJoinANewSpringTransaction(final String wrapper) throws SQLException {
        final JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:fresh_holder_" + System.nanoTime());
        final AtomicReference<Runnable> callback = new AtomicReference<>();
        final DataSource target = callbackSource(db, "commit", callback, new AtomicInteger(), null);
        final DataSource source = switch (wrapper) {
            case "direct" -> target;
            case "proxy" -> new TransactionAwareDataSourceProxy(target);
            default -> new SpringAlias(new TransactionAwareDataSourceProxy(target));
        };
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(target);
        SpringTransactionTracker.register(manager);
        final TransactionTemplate supports = new TransactionTemplate(manager);
        supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);
        final TransactionTemplate independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try (Connection observer = db.getConnection()) {
            JdbcUtil.executeUpdate(observer, "CREATE TABLE items (id INT PRIMARY KEY)");
            supports.executeWithoutResult(status -> {
                try (var local = JdbcUtil.beginTransaction(source)) {
                    JdbcUtil.executeUpdate(local.connection(), "INSERT INTO items VALUES (1)");
                    callback.set(() -> independent.executeWithoutResult(inner -> {
                        try (var participant = JdbcUtil.beginTransaction(source)) {
                            assertTrue(participant.context().isSpringParticipating());
                            JdbcUtil.executeUpdate(participant.connection(), "INSERT INTO items VALUES (2)");
                            participant.commit();
                            inner.setRollbackOnly();
                        } catch (final SQLException e) {
                            throw new AssertionError(e);
                        }
                    }));
                    local.commit();
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
                assertNull(callback.get());
            });
            assertEquals(List.of(1), readIds(observer));
        }
    }

    @ParameterizedTest
    @CsvSource({ "commit,0", "rollback,0", "failedBegin,0", "failedRollback,0", "commit,1", "rollback,1", "failedBegin,1", "failedRollback,1",
            "failedRollback,2" })
    void localCleanupWhileSpringSuspendsTheOriginalHolder(final String phase, final int proxyDepth) {
        final JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:suspended_" + System.nanoTime());
        final AtomicReference<Runnable> callback = new AtomicReference<>();
        final boolean begin = phase.equals("failedBegin");
        final SQLException failure = new SQLException(phase);
        final DataSource target = callbackSource(db, begin ? "setAutoCommit" : "rollback", callback, new AtomicInteger(), failure);
        final DataSource source = switch (proxyDepth) {
            case 0 -> target;
            case 1 -> new TransactionAwareDataSourceProxy(target);
            default -> new TransactionAwareDataSourceProxy(new TransactionAwareDataSourceProxy(target));
        };
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(target);
        SpringTransactionTracker.register(manager);
        final TransactionTemplate supports = new TransactionTemplate(manager);
        supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);
        final TransactionTemplate independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        supports.executeWithoutResult(status -> {
            if (begin) {
                final AtomicReference<TransactionStatus> inner = new AtomicReference<>();
                callback.set(() -> inner.set(manager.getTransaction(independent)));
                try {
                    assertSame(failure, assertThrows(UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(source)).getCause());
                } finally {
                    manager.rollback(inner.get());
                }
            } else {
                try (var local = JdbcUtil.beginTransaction(source)) {
                    independent.executeWithoutResult(inner -> {
                        if (phase.equals("failedRollback")) {
                            callback.set(() -> {
                            });
                            assertSame(failure, assertThrows(UncheckedSQLException.class, local::rollback).getCause());
                        } else if (phase.equals("commit")) {
                            local.commit();
                        } else {
                            local.rollback();
                        }
                    });
                }
            }
            final Connection resumed = JdbcUtil.getConnection(source);
            try {
                assertFalse(resumed.isClosed());
                assertTrue(resumed.getAutoCommit());
            } catch (final SQLException e) {
                throw new AssertionError(e);
            } finally {
                JdbcUtil.releaseConnection(resumed, source);
            }
        });
        assertFalse(TransactionSynchronizationManager.hasResource(target));
        assertFalse(TransactionSynchronizationManager.hasResource(source));
    }

    // ---- Unsynchronized savepoint / deferred participant rollback ----

    @Test
    void unsynchronizedSavepointRollbackReportsFatalRestorationAfterRunningEveryParticipant() throws SQLException {
        final DataSource first = mock(DataSource.class);
        final DataSource second = mock(DataSource.class);
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
        final var owner = SpringTransactionOwners.began(new Object(), holder, () -> false, "shared holder");
        final Object nested = new Object();
        final AtomicInteger calls = new AtomicInteger();
        final InternalError fatal = new InternalError("ID setter");

        TransactionSynchronizationManager.bindResource(first, holder);
        TransactionSynchronizationManager.bindResource(second, holder);
        try (SqlTransaction a = JdbcUtil.beginTransaction(first);
             SqlTransaction b = JdbcUtil.beginTransaction(second)) {
            owner.forEachParticipantLog(true, log -> {
                log.mark(nested);
                log.add(() -> {
                    if (calls.incrementAndGet() == 1) {
                        throw fatal;
                    }
                    throw new AssertionError("ordinary setter error");
                });
            });

            assertSame(fatal, assertThrows(InternalError.class,
                    () -> owner.forEachParticipantLog(false, log -> log.completeNestedRollback(nested, JdbcUtil.SpringRollbackActions::logSavepointFailure))));
            assertEquals(2, calls.get());
            assertEquals(1, fatal.getSuppressed().length);
            assertEquals("ordinary setter error", fatal.getSuppressed()[0].getMessage());
            b.commit();
            a.commit();
        } finally {
            owner.completed();
            TransactionSynchronizationManager.unbindResource(second);
            TransactionSynchronizationManager.unbindResource(first);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void deferredParticipantRollbackReportsFatalActionErrorsWhenTheSavepointReservationIsCancelled(final boolean fatal) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
        final var owner = SpringTransactionOwners.began(new Object(), holder, () -> false, "deferred rollback");
        final Object scope = new Object();
        final var reservation = new RollbackActionLog.SavepointReservation(scope);
        final AtomicInteger actions = new AtomicInteger();
        final Error error = fatal ? new InternalError("deferred ID setter") : new AssertionError("deferred ID setter");

        TransactionSynchronizationManager.bindResource(ds, holder);
        try (SqlTransaction participant = JdbcUtil.beginTransaction(ds)) {
            participant.context().addRollbackAction(actions::incrementAndGet);
            participant.context().addRollbackAction(() -> {
                throw error;
            });
            owner.forEachParticipantLog(true, log -> log.mark(reservation));
            participant.rollbackIfNotCommitted();
            assertEquals(0, actions.get());
            assertEquals(SqlTransaction.Status.ROLLED_BACK, participant.status());

            if (fatal) {
                assertSame(error, assertThrows(InternalError.class, reservation::cancel));
            } else {
                reservation.cancel();
            }
            assertEquals(1, actions.get());
            reservation.cancel();
            assertEquals(1, actions.get());
        } finally {
            owner.completed();
            TransactionSynchronizationManager.unbindResource(ds);
            Reference.reachabilityFence(scope);
        }
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "true,true" })
    void savepointCallbacksCanOpenOtherTransactionsWithoutSkippingSiblingParticipants(final boolean warningFails, final boolean fatalSecondWarning)
            throws SQLException {
        final DataSource first = mock(DataSource.class);
        final DataSource second = mock(DataSource.class);
        final DataSource other = mock(DataSource.class);
        when(other.getConnection()).thenReturn(mock(Connection.class));
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class), true);
        final var owner = SpringTransactionOwners.began(new Object(), holder, () -> false, "shared holder");
        final Object nested = new Object();
        final AtomicInteger calls = new AtomicInteger();

        TransactionSynchronizationManager.bindResource(first, holder);
        TransactionSynchronizationManager.bindResource(second, holder);
        try (SqlTransaction a = JdbcUtil.beginTransaction(first);
             SqlTransaction b = JdbcUtil.beginTransaction(second)) {
            owner.forEachParticipantLog(true, log -> {
                log.mark(nested);
                log.add(() -> {
                    try (SqlTransaction independent = JdbcUtil.beginTransaction(other)) {
                        independent.commit();
                    }
                    calls.incrementAndGet();
                    if (warningFails) {
                        throw new IllegalStateException("ID setter");
                    }
                });
            });

            final List<Error> warnings = new ArrayList<>();
            final Runnable rollback = () -> owner.forEachParticipantLog(false, log -> log.completeNestedRollback(nested, failure -> {
                final Error warning = fatalSecondWarning && !warnings.isEmpty() ? new InternalError("fatal warning") : new AssertionError("failed warning");
                warnings.add(warning);
                throw warning;
            }));
            if (warningFails) {
                final Error failure = assertThrows(Error.class, rollback::run);
                assertEquals(2, warnings.size());
                assertSame(fatalSecondWarning ? warnings.getLast() : warnings.getFirst(), failure);
                assertEquals("ID setter", failure.getSuppressed()[0].getMessage());
                assertSame(fatalSecondWarning ? warnings.getFirst() : warnings.getLast(), failure.getSuppressed()[1]);
            } else {
                rollback.run();
            }
            assertEquals(2, calls.get());
            b.commit();
            a.commit();
        } finally {
            owner.completed();
            TransactionSynchronizationManager.unbindResource(second);
            TransactionSynchronizationManager.unbindResource(first);
        }
    }

    @Test
    void callOutsideTransactionDeliversUnsynchronizedNestedCommitAndRollbackToSuspendedParticipant() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:suspended_nested_" + UUID.randomUUID());
        try (Connection keeper = ds.getConnection()) {
            JdbcUtil.executeUpdate(keeper, "CREATE TABLE tx_ctx_fix_row (id BIGINT PRIMARY KEY)");
            final RowDao dao = JdbcUtil.createDao(RowDao.class, ds);
            final DataSourceTransactionManager tm = new DataSourceTransactionManager(ds);
            tm.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER);
            SpringTransactionTracker.register(tm);

            // Case 1: nested commit executed inside runOutsideTransaction releases mark on suspended participant.
            final var outer1 = tm.getTransaction(new DefaultTransactionDefinition());
            final Row e1 = new Row();
            final Row e2 = new Row();
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
                dao.insert(e1);
                final long e1Id = e1.getId();
                final var nested = tm.getTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED));
                dao.insert(e2);
                final long e2Id = e2.getId();
                assertTrue(e1Id > 0 && e2Id > 0);

                tran.runOutsideTransaction(() -> tm.commit(nested));

                tran.rollbackIfNotCommitted();
                assertEquals(0L, e1.getId(), "e1 ID must be restored after outer participant rollback");
                assertEquals(0L, e2.getId(), "e2 ID must be restored after outer participant rollback");
            } finally {
                tm.rollback(outer1);
            }

            // Case 2: nested rollback executed inside runOutsideTransaction restores e2 immediately on suspended participant.
            final var outer2 = tm.getTransaction(new DefaultTransactionDefinition());
            final Row e3 = new Row();
            final Row e4 = new Row();
            try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
                dao.insert(e3);
                final long e3Id = e3.getId();
                final var nested = tm.getTransaction(new DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_NESTED));
                dao.insert(e4);
                assertTrue(e3Id > 0 && e4.getId() > 0);

                tran.runOutsideTransaction(() -> tm.rollback(nested));
                assertEquals(0L, e4.getId(), "e4 ID must be restored immediately when nested rolls back inside runOutsideTransaction");
                assertEquals(e3Id, e3.getId(), "e3 ID must remain while outer transaction is still open");

                tran.rollbackIfNotCommitted();
                assertEquals(0L, e3.getId());
            } finally {
                tm.rollback(outer2);
            }
        }
    }

    // ---- callOutsideTransaction, exact registry lookup, shadowed chains, and concurrent churn ----

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void runOutsideTransaction_leakedRollbackCallbackCannotCommitOrJoinTheSuspendedWork(final boolean springOwned) throws SQLException {
        final JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:outside_cleanup_" + System.nanoTime());
        final DataSourceTransactionManager manager = new DataSourceTransactionManager(db);
        SpringTransactionTracker.register(manager);
        final TransactionTemplate template = new TransactionTemplate(manager);
        template.setPropagationBehavior(springOwned ? TransactionDefinition.PROPAGATION_REQUIRED : TransactionDefinition.PROPAGATION_SUPPORTS);

        try (Connection observer = db.getConnection()) {
            JdbcUtil.executeUpdate(observer, "CREATE TABLE items (id INT PRIMARY KEY)");
            template.executeWithoutResult(status -> {
                try (SqlTransaction outer = JdbcUtil.beginTransaction(db)) {
                    JdbcUtil.executeUpdate(db, "INSERT INTO items VALUES (1)");
                    final var leak = assertThrows(IllegalStateException.class, () -> outer.runOutsideTransaction(() -> {
                        final SqlTransaction unclosed = JdbcUtil.beginTransaction(db);
                        unclosed.context().addRollbackAction(() -> {
                            try (SqlTransaction cleanup = JdbcUtil.beginTransaction(db)) {
                                JdbcUtil.executeUpdate(db, "INSERT INTO items VALUES (2)");
                                cleanup.commit();
                            } catch (final SQLException e) {
                                throw new AssertionError(e);
                            }
                        });
                    }));
                    assertEquals(0, leak.getSuppressed().length);
                    assertSame(outer.context(), CreatedBy.JDBC_UTIL.current(db));
                    assertTrue(JdbcUtil.isSpringTransactionalUsed(db));
                    assertEquals(List.of(2), readIds(observer));
                    if (springOwned) {
                        outer.commit();
                        status.setRollbackOnly();
                    }
                } catch (final SQLException e) {
                    throw new AssertionError(e);
                }
            });
            assertEquals(List.of(2), readIds(observer));
        }
    }

    @Test
    public void testGetTransactionFindsOpenTransaction() throws Exception {
        final DataSource ds = stubDataSource();

        assertNull(registered(ds));

        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

        try {
            final TransactionContext current = registered(ds);
            assertNotNull(current);
            assertSame(tran.connection(), current.connection());
            assertTrue(current.toString().startsWith("TransactionContext={id="));
            assertNull(registered(stubDataSource()));
        } finally {
            tran.rollbackIfNotCommitted();
        }

        assertNull(registered(ds));
    }

    @Test
    void outsideCallbackUnlinksARegistrationEvenWhenItHasNoOpenScope() throws SQLException {
        final DataSource ds = stubDataSource();
        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds)) {
            final TransactionContext incomplete = new TransactionContext(ds, stubConnection(), IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, true, false);
            try {
                final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                    assertNull(TransactionContext.putTransaction(incomplete));
                    assertEquals(0, incomplete.depth());
                }));

                assertTrue(failure.getMessage().contains("JdbcUtil.runOutsideTransaction"), failure::getMessage);
                assertSame(outer.context(), registered(ds));
                outer.commit();
            } finally {
                incomplete.complete(null);
            }
        }
        assertNull(registered(ds));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void outsideCallbackCleansUpAllShadowedRegistrationsAndReportsRollbackFailuresInOrder(final boolean oldestFails) throws SQLException {
        final DataSource ds = stubDataSource();
        final var middleFailure = new IllegalStateException("middle rollback");
        final var oldestFailure = new IllegalStateException("oldest rollback");

        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds);
             SqlTransaction oldest = detachedScope(ds);
             SqlTransaction middle = detachedScope(ds);
             SqlTransaction newest = detachedScope(ds)) {
            doThrow(middleFailure).when(middle.connection()).rollback();
            if (oldestFails) {
                doThrow(oldestFailure).when(oldest.connection()).rollback();
            }

            final var leak = assertThrows(IllegalStateException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                assertNull(TransactionContext.putTransaction(oldest.context()));
                assertSame(oldest.context(), TransactionContext.putTransaction(middle.context()));
                assertSame(middle.context(), TransactionContext.putTransaction(newest.context()));
            }));

            assertTrue(leak.getMessage().contains("could not be rolled back"), leak::getMessage);
            assertEquals(oldestFails ? List.of(middleFailure, oldestFailure) : List.of(middleFailure), List.of(leak.getSuppressed()));
            assertEquals(SqlTransaction.Status.ROLLED_BACK, newest.status());
            assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, middle.status());
            assertEquals(oldestFails ? SqlTransaction.Status.FAILED_ROLLBACK : SqlTransaction.Status.ROLLED_BACK, oldest.status());
            assertSame(outer.context(), registered(ds));
            outer.commit();
        }
        assertNull(registered(ds));
    }

    @Test
    void closingTheHeadSkipsARegistrationThatNeverOpenedAScope() throws SQLException {
        final DataSource ds = stubDataSource();
        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds)) {
            final TransactionContext incomplete = new TransactionContext(ds, stubConnection(), IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, true, false);
            final TransactionContext head = new TransactionContext(ds, stubConnection(), IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, true, false);
            try (SqlTransaction current = head.enterScope(IsolationLevel.DEFAULT)) {
                assertSame(outer.context(), TransactionContext.putTransaction(incomplete));
                assertSame(incomplete, TransactionContext.putTransaction(head));
                assertSame(head, registered(ds));
                current.commit();
            } finally {
                incomplete.complete(null);
            }
            assertSame(outer.context(), registered(ds));
            outer.commit();
        }
        assertNull(registered(ds));
    }

    @Test
    void committingAnotherContextsScopeLeavesBothTransactionsOpen() throws SQLException {
        final DataSource a = stubDataSource();
        final DataSource b = stubDataSource();
        try (SqlTransaction first = JdbcUtil.beginTransaction(a);
             SqlTransaction second = JdbcUtil.beginTransaction(b)) {
            final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> first.context().commit(second));
            assertTrue(failure.getMessage().contains("scope is not open"), failure::getMessage);
            assertSame(first.context(), registered(a));
            assertSame(second.context(), registered(b));
            first.commit();
            second.commit();
        }
        assertNull(registered(a));
        assertNull(registered(b));
    }

    @Test
    public void testCallOutsideTransactionSuspendsAndRestoresOpenTransaction() throws Exception {
        final DataSource ds = stubDataSource();
        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

        try {
            final TransactionContext before = registered(ds);

            assertEquals("outside", JdbcUtil.callOutsideTransaction(ds, () -> {
                assertNull(registered(ds));
                return "outside";
            }));

            assertSame(before, registered(ds));
            assertTrue(tran.isActive());
        } finally {
            tran.rollbackIfNotCommitted();
        }
    }

    @Test
    public void testCallOutsideTransactionRollsBackLeakedTransactionAndRestoresOuter() throws Exception {
        final DataSource ds = stubDataSource();
        final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
        final AtomicReference<SqlTransaction> leaked = new AtomicReference<>();

        try {
            final TransactionContext before = registered(ds);

            final IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> JdbcUtil.runOutsideTransaction(ds, () -> leaked.set(JdbcUtil.beginTransaction(ds))));

            assertTrue(e.getMessage().contains("JdbcUtil.runOutsideTransaction"), e.getMessage());
            assertEquals(SqlTransaction.Status.ROLLED_BACK, leaked.get().status());
            assertSame(before, registered(ds));
            assertTrue(outer.isActive());
        } finally {
            outer.rollbackIfNotCommitted();
        }

        assertNull(registered(ds));
    }

    @Test
    public void testCallOutsideTransactionDetectsLeakWithoutTransactionOnEntry() throws Exception {
        final DataSource ds = stubDataSource();
        final AtomicReference<SqlTransaction> leaked = new AtomicReference<>();

        assertThrows(IllegalStateException.class, () -> JdbcUtil.callOutsideTransaction(ds, () -> {
            leaked.set(JdbcUtil.beginTransaction(ds));
            return null;
        }));

        assertEquals(SqlTransaction.Status.ROLLED_BACK, leaked.get().status());
        assertNull(registered(ds));
    }

    @Test
    void callOutsideTransaction_resumesSpringAndRestoresOuterChainWhenLeakCleanupThrowsError() throws SQLException {
        final JdbcDataSource ds = newH2DataSource();

        try (Connection keeper = ds.getConnection()) {
            final DataSourceTransactionManager manager = SpringTestTransactions.manager(ds);

            new TransactionTemplate(manager).executeWithoutResult(status -> {
                final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
                try {
                    final CreatedBy failingRegistry = mock(CreatedBy.class);
                    final AssertionError suspendFailure = new AssertionError("suspend failed");
                    doThrow(suspendFailure).when(failingRegistry).replace(ds, null);
                    final AtomicBoolean called = new AtomicBoolean();
                    assertSame(suspendFailure, assertThrows(AssertionError.class,
                            () -> TransactionContext.callOutsideTransaction(ds, failingRegistry, "outside", () -> called.compareAndSet(false, true))));
                    assertFalse(called.get());
                    verify(failingRegistry, never()).current(ds);
                    assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
                    assertSame(outer.context(), TransactionContext.getTransaction(ds, CreatedBy.JDBC_UTIL));

                    // 1. Leaked inner transaction rollback throws AssertionError (caught inside rollBackLeftOpen).
                    final AssertionError leakRollbackError = new AssertionError("leaked-rollback-error");

                    final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                        final SqlTransaction leaked = JdbcUtil.beginTransaction(ds);
                        leaked.context().addRollbackAction(() -> {
                            throw leakRollbackError;
                        });
                        // Intentionally leave 'leaked' open.
                    }));

                    assertTrue(List.of(thrown.getSuppressed()).contains(leakRollbackError));
                    assertTrue(JdbcUtil.isSpringTransactionalUsed(ds), "Spring participation must be resumed");
                    assertSame(outer.context(), TransactionContext.getTransaction(ds, CreatedBy.JDBC_UTIL),
                            "suspended outer transaction chain must be restored");

                    // 2. Catch block around resumeSpringTransactional: still cleans up leaked inner tx and restores outer chain.
                    final AssertionError resumeError = new AssertionError("resume-spring-error");
                    final AtomicReference<SqlTransaction> leakedRef = new AtomicReference<>();
                    try (MockedStatic<JdbcUtil> ju = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
                        ju.when(() -> JdbcUtil.resumeSpringTransactional(any())).thenAnswer(inv -> {
                            inv.callRealMethod();
                            throw resumeError;
                        });

                        final AssertionError thrownResume = assertThrows(AssertionError.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                            leakedRef.set(JdbcUtil.beginTransaction(ds));
                            // Intentionally leave leakedRef open.
                        }));

                        assertSame(resumeError, thrownResume);
                        assertTrue(List.of(thrownResume.getSuppressed()).stream().anyMatch(IllegalStateException.class::isInstance),
                                "leak IllegalStateException must be suppressed on resumeSpringTransactional failure");
                    }
                    assertEquals(SqlTransaction.Status.ROLLED_BACK, leakedRef.get().status(),
                            "leaked inner transaction must still be rolled back when resumeSpringTransactional fails");
                    assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
                    assertSame(outer.context(), TransactionContext.getTransaction(ds, CreatedBy.JDBC_UTIL),
                            "suspended outer transaction chain must be restored when resumeSpringTransactional fails");

                    // 2b. When cmd also fails while resumeSpringTransactional throws, cmd failure stays primary.
                    final IllegalArgumentException cmdFailure = new IllegalArgumentException("cmd-boom");
                    final AssertionError resumeError2 = new AssertionError("resume-spring-error-2");
                    try (MockedStatic<JdbcUtil> ju = mockStatic(JdbcUtil.class, CALLS_REAL_METHODS)) {
                        ju.when(() -> JdbcUtil.resumeSpringTransactional(any())).thenAnswer(inv -> {
                            inv.callRealMethod();
                            throw resumeError2;
                        });

                        final IllegalArgumentException thrownCmd = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                            throw cmdFailure;
                        }));

                        assertSame(cmdFailure, thrownCmd);
                        assertTrue(List.of(thrownCmd.getSuppressed()).contains(resumeError2));
                    }
                    assertTrue(JdbcUtil.isSpringTransactionalUsed(ds));
                    assertSame(outer.context(), TransactionContext.getTransaction(ds, CreatedBy.JDBC_UTIL));

                    // 3. Catch block around leak cleanup (TransactionContext.callOutsideTransaction): restores outer chain & resumes Spring.
                    final AssertionError innerRollbackError = new AssertionError("inner-rollback-error");
                    final AssertionError leakCleanupError = new AssertionError("leak-cleanup-block-error");
                    try (MockedStatic<JdbcFailures> jf = mockStatic(JdbcFailures.class, CALLS_REAL_METHODS)) {
                        jf.when(() -> JdbcFailures.addSuppressed(any(), same(innerRollbackError))).thenThrow(leakCleanupError);

                        final AssertionError thrownCleanup = assertThrows(AssertionError.class, () -> JdbcUtil.runOutsideTransaction(ds, () -> {
                            final SqlTransaction leaked = JdbcUtil.beginTransaction(ds);
                            leaked.context().addRollbackAction(() -> {
                                throw innerRollbackError;
                            });
                            // Intentionally leave 'leaked' open.
                        }));

                        assertSame(leakCleanupError, thrownCleanup);
                        assertTrue(List.of(thrownCleanup.getSuppressed()).stream().anyMatch(IllegalStateException.class::isInstance),
                                "constructed leakFailure must be attached to leakCleanupError");
                    }
                    assertTrue(JdbcUtil.isSpringTransactionalUsed(ds), "Spring participation must remain resumed after leak cleanup Error");
                    assertSame(outer.context(), TransactionContext.getTransaction(ds, CreatedBy.JDBC_UTIL),
                            "suspended outer transaction chain must be restored even when leak cleanup block throws Error");
                } finally {
                    outer.commit();
                }
            });
        }
    }

    @Test
    public void testExactLookupUnderConcurrentRegistryChurn() throws Exception {
        final DataSource ds = stubDataSource();
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicReference<Throwable> churnFailure = new AtomicReference<>();
        final List<Thread> churners = new ArrayList<>();

        for (int i = 0; i < 2; i++) {
            final DataSource other = stubDataSource();
            final Thread t = new Thread(() -> {
                try {
                    while (!stop.get()) {
                        JdbcUtil.beginTransaction(other).commit();
                    }
                } catch (final Throwable e) {
                    churnFailure.set(e);
                }
            }, "registry-churn-" + i);

            t.setDaemon(true);
            churners.add(t);
            t.start();
        }

        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

        try {
            final TransactionContext own = registered(ds);
            assertNotNull(own);

            final long deadline = System.nanoTime() + 500_000_000L;

            for (int i = 0; System.nanoTime() < deadline || i < 1_000; i++) {
                assertSame(own, registered(ds));

                JdbcUtil.runOutsideTransaction(ds, () -> assertNull(registered(ds)));

                assertSame(own, registered(ds));
            }

            assertTrue(tran.isActive());
        } finally {
            stop.set(true);

            for (final Thread t : churners) {
                t.join(10_000);
            }

            tran.rollbackIfNotCommitted();
        }

        assertNull(churnFailure.get());
        assertNull(registered(ds));
    }

    @Test
    void reentrantCommitDuringConnectionCommitOrRollbackReportsCompletingAndFailedCommitOutcomes() throws SQLException {
        // 1. Reentrant outer.commit() while Connection.commit() is running (_completing == true && _status == ACTIVE).
        final Connection commitConn = standardConnection();
        final DataSource commitDs = dataSourceOf(commitConn);
        final AtomicReference<SqlTransaction> activeOuterRef = new AtomicReference<>();
        final AtomicReference<IllegalStateException> activeReentrant = new AtomicReference<>();
        doAnswer(invocation -> {
            activeReentrant.set(assertThrows(IllegalStateException.class, () -> activeOuterRef.get().commit()));
            return null;
        }).when(commitConn).commit();

        try (SqlTransaction outer = JdbcUtil.beginTransaction(commitDs)) {
            activeOuterRef.set(outer);
            outer.commit();
        }
        assertTrue(activeReentrant.get().getMessage().contains("is completing"), activeReentrant.get().getMessage());

        // 2. Reentrant outer.commit() while Connection.rollback() is running on a MARKED_ROLLBACK transaction.
        final Connection markedConn = standardConnection();
        final DataSource markedDs = dataSourceOf(markedConn);
        final AtomicReference<SqlTransaction> markedOuterRef = new AtomicReference<>();
        final AtomicReference<IllegalStateException> markedReentrant = new AtomicReference<>();
        doAnswer(invocation -> {
            markedReentrant.set(assertThrows(IllegalStateException.class, () -> markedOuterRef.get().commit()));
            return null;
        }).when(markedConn).rollback();

        try (SqlTransaction outer = JdbcUtil.beginTransaction(markedDs)) {
            markedOuterRef.set(outer);
            try (SqlTransaction nested = JdbcUtil.beginTransaction(markedDs)) {
                nested.rollback();
            }
            assertThrows(RollbackOnlyException.class, outer::commit);
        }
        assertTrue(markedReentrant.get().getMessage().contains("is completing"), markedReentrant.get().getMessage());

        // 3. Reentrant outer.commit() inside automatic Connection.rollback() after a failed Connection.commit()
        //    (_completing == true && _status == FAILED_COMMIT && !_springParticipating -> "could not be committed").
        final Connection failedCommitConn = standardConnection();
        final DataSource failedCommitDs = dataSourceOf(failedCommitConn);
        final AtomicReference<SqlTransaction> failedOuterRef = new AtomicReference<>();
        final AtomicReference<IllegalStateException> failedReentrant = new AtomicReference<>();
        doThrow(new SQLException("commit failed")).when(failedCommitConn).commit();
        doAnswer(invocation -> {
            failedReentrant.set(assertThrows(IllegalStateException.class, () -> failedOuterRef.get().commit()));
            return null;
        }).when(failedCommitConn).rollback();

        try (SqlTransaction outer = JdbcUtil.beginTransaction(failedCommitDs)) {
            failedOuterRef.set(outer);
            assertThrows(UncheckedSQLException.class, outer::commit);
        }
        assertTrue(failedReentrant.get().getMessage().contains("could not be committed"), failedReentrant.get().getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void commitOpenScopeAttachesRollbackAndLeakedScopeFailuresWhenExitThrowsAfterOutermostPop() throws Exception {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
        final SQLException rollbackSql = new SQLException("rollback failed after pop");
        doThrow(rollbackSql).when(conn).rollback();

        final Field registrationsField = CreatedBy.class.getDeclaredField("registrations");
        registrationsField.setAccessible(true);
        final ThreadLocal<IdentityHashMap<DataSource, TransactionContext>> registrations = (ThreadLocal<IdentityHashMap<DataSource, TransactionContext>>) registrationsField
                .get(CreatedBy.JDBC_UTIL);

        final AssertionError exitBoom = new AssertionError("replace failed after pop");
        final AtomicBoolean failRemove = new AtomicBoolean(false);
        final IdentityHashMap<DataSource, TransactionContext> failingMap = new IdentityHashMap<>() {
            private static final long serialVersionUID = 1L;

            @Override
            public TransactionContext remove(final Object key) {
                if (failRemove.get() && key == ds) {
                    failRemove.set(false);
                    throw exitBoom;
                }
                return super.remove(key);
            }
        };

        registrations.set(failingMap);
        try {
            final SqlTransaction outer = JdbcUtil.beginTransaction(ds);
            final SqlTransaction leaked = JdbcUtil.beginTransaction(ds);
            failRemove.set(true);
            final AssertionError thrown = assertThrows(AssertionError.class, outer::commit);
            assertSame(exitBoom, thrown);
            assertEquals(SqlTransaction.Status.FAILED_ROLLBACK, outer.status());
            assertTrue(leaked.isExitedByEnclosingScope());

            final List<Throwable> suppressed = List.of(thrown.getSuppressed());
            assertTrue(suppressed.stream().anyMatch(e -> e instanceof UncheckedSQLException && e.getCause() == rollbackSql), suppressed::toString);
            assertTrue(suppressed.stream().anyMatch(e -> e instanceof IllegalStateException && e.getMessage().contains("never completed")),
                    suppressed::toString);
            outer.close();
        } finally {
            registrations.remove();
        }
    }

    @Test
    void nestedCommitExitFailureWithoutLeakHandlesAlreadyMarkedRollbackAndActiveCompensatedCases() throws SQLException {
        // Case A: transaction is already MARKED_ROLLBACK (wasActive == false, leaked == false) when nested commit fails isolation restore.
        final Connection connA = standardConnection();
        final DataSource dsA = dataSourceOf(connA);
        try (SqlTransaction outer = JdbcUtil.beginTransaction(dsA, IsolationLevel.READ_COMMITTED)) {
            try (SqlTransaction firstNested = JdbcUtil.beginTransaction(dsA)) {
                firstNested.rollback();
            }
            assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());

            try (SqlTransaction secondNested = JdbcUtil.beginTransaction(dsA, IsolationLevel.SERIALIZABLE)) {
                doThrow(new SQLException("restore READ_COMMITTED failed")).when(connA).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                assertThrows(UncheckedSQLException.class, secondNested::commit);
                assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
                doNothing().when(connA).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            }
        }

        // Case B: transaction is ACTIVE (wasActive == true, leaked == false); restoring outer isolation fails,
        //         compensating restore to SERIALIZABLE succeeds, so status remains ACTIVE.
        final Connection connB = standardConnection();
        final DataSource dsB = dataSourceOf(connB);
        try (SqlTransaction outer = JdbcUtil.beginTransaction(dsB, IsolationLevel.READ_COMMITTED)) {
            try (SqlTransaction nested = JdbcUtil.beginTransaction(dsB, IsolationLevel.SERIALIZABLE)) {
                doThrow(new SQLException("transient restore failure")).when(connB).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                assertThrows(UncheckedSQLException.class, nested::commit);
                assertEquals(SqlTransaction.Status.ACTIVE, outer.status(), "successful compensating restore keeps transaction ACTIVE");
                doNothing().when(connB).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                nested.commit();
            }
            outer.commit();
        }
    }

    @Test
    void collectParticipantLogsSkipsAbsentLogWhenCreateDisabledOrContextCompleted() throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
        final ConnectionHolder holder = new ConnectionHolder(conn, true);
        final var owner = SpringTransactionOwners.began(new Object(), holder, () -> false, "collect-logs");
        TransactionSynchronizationManager.bindResource(ds, holder);
        try {
            final TransactionContext openCtx = new TransactionContext(ds, conn, IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, false, true);
            openCtx.enterScope(IsolationLevel.DEFAULT);

            final List<RollbackActionLog> logs = new ArrayList<>();
            // Open participant without rollback actions and createIfAbsent == false -> allocates nothing.
            openCtx.collectParticipantLogs(owner, false, logs);
            assertTrue(logs.isEmpty());

            // Completed participant (depth() == 0) without rollback actions and createIfAbsent == true -> allocates nothing.
            final TransactionContext completedCtx = new TransactionContext(ds, conn, IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, false, true);
            assertEquals(0, completedCtx.depth());
            completedCtx.collectParticipantLogs(owner, true, logs);
            assertTrue(logs.isEmpty());

            // Open participant with createIfAbsent == true -> allocates and collects log.
            openCtx.collectParticipantLogs(owner, true, logs);
            assertEquals(1, logs.size());
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(ds);
            owner.completed();
        }
    }

    @Test
    void rollbackActionRethrowingSameVirtualMachineErrorAsRollbackDoesNotSelfSuppress() throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
        final InternalError fatal = new InternalError("shared-vme");
        doThrow(fatal).when(conn).rollback();

        try (SqlTransaction outer = JdbcUtil.beginTransaction(ds)) {
            outer.context().addRollbackAction(() -> {
                throw fatal;
            });
            final InternalError thrown = assertThrows(InternalError.class, outer::rollback);
            assertSame(fatal, thrown);
            assertEquals(0, thrown.getSuppressed().length, "same VirtualMachineError instance must not self-suppress");
        }
    }

    @Test
    void completePropagatesLogFailureWhenNoPrimaryFailureAndHandlesVirtualMachineErrorDiagnostics() throws SQLException {
        // 1. complete(null) propagates non-null logFailure (hits complete(Throwable) if (logFailure != null)).
        final Connection closeConn = standardConnection();
        final DataSource closeDs = dataSourceOf(closeConn);
        final TransactionContext ctx = new TransactionContext(closeDs, closeConn, IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, true, false);
        doThrow(new SQLException("reset autoCommit failed")).when(closeConn).setAutoCommit(true);
        final AssertionError resetLogError = new AssertionError("reset-warn-error");
        FailingLogAppender.withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to reset autoCommit", new AtomicInteger(), () -> resetLogError,
                () -> assertSame(resetLogError, assertThrows(AssertionError.class, () -> ctx.complete(null))));

        // 2. complete(primaryFailure, logFailure) when diagnostics is VirtualMachineError:
        //    (a) primaryFailure is already a VirtualMachineError -> primaryFailure stays primary with diagnostics suppressed.
        final Connection vmePrimaryConn = standardConnection();
        final DataSource vmePrimaryDs = dataSourceOf(vmePrimaryConn);
        final InternalError primaryVme = new InternalError("rollback-vme");
        final StackOverflowError diagVmeA = new StackOverflowError("abort-log-vme-a");
        doThrow(primaryVme).when(vmePrimaryConn).rollback();
        doThrow(new SQLException("abort failed")).when(vmePrimaryConn).abort(any());
        FailingLogAppender.withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to abort the connection", new AtomicInteger(), () -> diagVmeA, () -> {
            try (SqlTransaction tx = JdbcUtil.beginTransaction(vmePrimaryDs)) {
                final InternalError thrown = assertThrows(InternalError.class, tx::rollback);
                assertSame(primaryVme, thrown);
                assertTrue(List.of(thrown.getSuppressed()).contains(diagVmeA));
            }
        });

        //    (b) primaryFailure is non-VME, diagnostics is VME, cleanup.failure() is null -> diagnostics propagates with primary suppressed.
        final Connection noCleanupFailConn = standardConnection();
        final DataSource noCleanupFailDs = dataSourceOf(noCleanupFailConn);
        final StackOverflowError diagVmeB = new StackOverflowError("abort-log-vme-b");
        doThrow(new SQLException("rollback failed b")).when(noCleanupFailConn).rollback();
        doThrow(new SQLException("abort failed b")).when(noCleanupFailConn).abort(any());
        FailingLogAppender.withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to abort the connection", new AtomicInteger(), () -> diagVmeB, () -> {
            try (SqlTransaction tx = JdbcUtil.beginTransaction(noCleanupFailDs)) {
                final StackOverflowError thrown = assertThrows(StackOverflowError.class, tx::rollback);
                assertSame(diagVmeB, thrown);
                assertTrue(List.of(thrown.getSuppressed()).stream().anyMatch(UncheckedSQLException.class::isInstance),
                        () -> List.of(thrown.getSuppressed()).toString());
            }
        });

        //    (c) primaryFailure is non-VME, diagnostics is VME, cleanup.failure() is non-VME Error ->
        //        cleanup.failure() is attached to primaryFailure before diagnostics propagates.
        final Connection withCleanupFailConn = standardConnection();
        final DataSource withCleanupFailDs = dataSourceOf(withCleanupFailConn);
        final StackOverflowError diagVmeC = new StackOverflowError("abort-log-vme-c");
        final AssertionError closeCleanupErr = new AssertionError("close-cleanup-err");
        doThrow(new SQLException("rollback failed c")).when(withCleanupFailConn).rollback();
        doThrow(new SQLException("abort failed c")).when(withCleanupFailConn).abort(any());
        doThrow(closeCleanupErr).when(withCleanupFailConn).close();
        FailingLogAppender.withLoggerThrowingErrorOn(SqlTransaction.class, "Failed to abort the connection", new AtomicInteger(), () -> diagVmeC, () -> {
            JdbcUtil.runIgnoringSpringTransaction(() -> {
                try (SqlTransaction tx = JdbcUtil.beginTransaction(withCleanupFailDs)) {
                    final StackOverflowError thrown = assertThrows(StackOverflowError.class, tx::rollback);
                    assertSame(diagVmeC, thrown);
                    final Throwable suppressedPrimary = List.of(thrown.getSuppressed())
                            .stream()
                            .filter(UncheckedSQLException.class::isInstance)
                            .findFirst()
                            .orElseThrow();
                    assertTrue(List.of(suppressedPrimary.getSuppressed()).contains(closeCleanupErr),
                            () -> List.of(suppressedPrimary.getSuppressed()).toString());
                }
            });
        });
    }

    @Test
    void participatingResetAndCloseConnectionReturnsDiagnosticFromFallbackClose() throws SQLException {
        final Connection holderConn = standardConnection();
        final DataSource ds = dataSourceOf(holderConn);
        final ConnectionHolder holder = new ConnectionHolder(holderConn, true);
        final var owner = SpringTransactionOwners.began(new Object(), holder, () -> false, "spring-close-diag");
        final AssertionError closeDiag = new AssertionError("spring-fallback-close-log");

        TransactionSynchronizationManager.bindResource(ds, holder);
        try {
            final TransactionContext participating = new TransactionContext(ds, holderConn, IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, true, true);
            try (var jdbc = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbc.when(() -> JdbcUtil.releaseSpringManagedConnection(holderConn, ds)).thenReturn(closeDiag);
                assertSame(closeDiag, assertThrows(AssertionError.class, () -> participating.complete(null)));
            }
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(ds);
            owner.completed();
        }
    }

    @Test
    void localSpringBindingSharingCoversSameSourceNullTargetsDirectUnwrappedAndNonProxyAlias() throws SQLException {
        final Connection conn = standardConnection();
        final DataSource ds = dataSourceOf(conn);
        final DataSource otherDs = mock(DataSource.class);
        final Object directHolder = new ConnectionHolder(conn);
        final Object targetHolder = new ConnectionHolder(conn);
        final Object unrelatedHolder = new ConnectionHolder(conn);

        // 1. Context without _localSpringBinding.
        final TransactionContext noBinding = new TransactionContext(ds, conn, IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, false, false, null);
        assertFalse(noBinding.hasLocalSpringBindingForOtherSource(otherDs));
        assertFalse(noBinding.sharesLocalSpringResource(otherDs, directHolder, targetHolder));

        // 2. Context with _localSpringBinding on ds == target where directResource is null -> directHeld == null && targetHeld == null.
        final TransactionContext nullDirect = new TransactionContext(ds, conn, IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, false, false,
                new JdbcUtil.SpringBinding(ds, ds, null));
        assertFalse(nullDirect.hasLocalSpringBindingForOtherSource(ds));
        assertTrue(nullDirect.hasLocalSpringBindingForOtherSource(otherDs));
        assertFalse(nullDirect.sharesLocalSpringResource(ds, directHolder, targetHolder));
        assertFalse(nullDirect.sharesLocalSpringResource(otherDs, directHolder, targetHolder));

        // 3. Context with non-null directHolder and distinct targetHolder via TransactionAwareDataSourceProxy.
        final BindingFixture fixture = new BindingFixture();
        final TransactionContext boundCtx = fixture.capture(fixture.outer);
        assertFalse(boundCtx.hasLocalSpringBindingForOtherSource(fixture.outer));
        assertFalse(boundCtx.sharesLocalSpringResource(fixture.outer, fixture.outerHolder, fixture.targetHolder));
        // directHeld matches directBound vs unwrappedBound.
        assertTrue(boundCtx.sharesLocalSpringResource(fixture.other, fixture.outerHolder, unrelatedHolder));
        assertTrue(boundCtx.sharesLocalSpringResource(fixture.other, unrelatedHolder, fixture.outerHolder));
        // targetHeld matches directBound vs unwrappedBound.
        assertTrue(boundCtx.sharesLocalSpringResource(fixture.other, fixture.targetHolder, unrelatedHolder));
        assertTrue(boundCtx.sharesLocalSpringResource(fixture.other, unrelatedHolder, fixture.targetHolder));
        // Neither directHeld, targetHeld, nor intermediate layers match unrelatedHolder.
        assertFalse(boundCtx.sharesLocalSpringResource(fixture.other, unrelatedHolder, unrelatedHolder));

        // 4. InfrastructureProxy wrapping a plain DataSource (not a TransactionAwareDataSourceProxy) ->
        //    hits alias.getWrappedObject() instanceof TransactionAwareDataSourceProxy == false in sharesIntermediateLocalSpringResource.
        final DataSource plainTarget = mock(DataSource.class);
        final DataSource plainAlias = (DataSource) Proxy.newProxyInstance(TransactionContextTest.class.getClassLoader(),
                new Class<?>[] { DataSource.class, org.springframework.core.InfrastructureProxy.class }, (proxy, method, args) -> {
                    if ("getWrappedObject".equals(method.getName())) {
                        return plainTarget;
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    return null;
                });
        // TransactionSynchronizationManager unwraps InfrastructureProxy to plainTarget, so bind plainTarget once.
        TransactionSynchronizationManager.bindResource(plainTarget, targetHolder);
        try {
            final TransactionContext aliasCtx = new TransactionContext(plainAlias, conn, IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, false, false,
                    new JdbcUtil.SpringBinding(plainAlias, plainTarget, targetHolder));
            assertFalse(aliasCtx.sharesLocalSpringResource(otherDs, unrelatedHolder, unrelatedHolder));
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(plainTarget);
        }
    }

    // ---- Shared helpers ----

    private static JdbcDataSource newH2DataSource() {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:tx_context_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static Connection standardConnection() throws SQLException {
        final Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        return conn;
    }

    private static Connection noneReportingConnection() throws SQLException {
        final Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_NONE);
        doThrow(new SQLException("Invalid isolation level: 0")).when(conn).setTransactionIsolation(Connection.TRANSACTION_NONE);
        return conn;
    }

    private static DataSource dataSourceOf(final Connection conn) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(conn);
        return ds;
    }

    private static DataSource stubDataSource() throws SQLException {
        final DataSource ds = mock(DataSource.class, Mockito.withSettings().stubOnly());
        when(ds.getConnection()).thenAnswer(invocation -> stubConnection());
        return ds;
    }

    private static Connection stubConnection() throws SQLException {
        final Connection conn = mock(Connection.class, Mockito.withSettings().stubOnly());
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        return conn;
    }

    private static TransactionContext registered(final DataSource ds) {
        return TransactionContext.getTransaction(ds, CreatedBy.JDBC_UTIL);
    }

    private static SqlTransaction detachedScope(final DataSource ds) throws SQLException {
        return new TransactionContext(ds, stubConnection(), IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, true, false).enterScope(IsolationLevel.DEFAULT);
    }

    private static SqlTransaction beginWithRollbackAction(final Connection conn, final AtomicInteger rollbackActions) throws SQLException {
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
            assertThrows(Throwable.class, action::run);
        }
        assertTrue(wrappers.get() > 0, "the failure was not wrapped");
    }

    private static DataSource callbackSource(final DataSource db, final String methodName, final AtomicReference<Runnable> driverCallback,
            final AtomicInteger connections, final SQLException failure) {
        return new DelegatingDataSource(db) {
            @Override
            public Connection getConnection() throws SQLException {
                connections.incrementAndGet();
                final Connection delegate = super.getConnection();
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class }, (instance, method, args) -> {
                    if (methodName.equals(method.getName())) {
                        final Runnable once = driverCallback.getAndSet(null);
                        if (once != null) {
                            once.run();
                            if (failure != null) {
                                throw failure;
                            }
                        }
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
            }
        };
    }

    private static List<Integer> readIds(final Connection connection) {
        try {
            return JdbcUtil.prepareQuery(connection, "SELECT id FROM items ORDER BY id").list(Integer.class);
        } catch (final SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static final class BindingFixture {
        final DataSource target = mock(DataSource.class);
        final TransactionAwareDataSourceProxy middle = new TransactionAwareDataSourceProxy(target);
        final TransactionAwareDataSourceProxy outer = new TransactionAwareDataSourceProxy(middle);
        final DataSource other = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final ConnectionHolder outerHolder = new ConnectionHolder(connection);
        final ConnectionHolder middleHolder = new ConnectionHolder(connection);
        final ConnectionHolder targetHolder = new ConnectionHolder(connection);

        TransactionContext capture(final DataSource source) throws SQLException {
            TransactionSynchronizationManager.bindResource(source, outerHolder);
            TransactionSynchronizationManager.bindResource(middle, middleHolder);
            TransactionSynchronizationManager.bindResource(target, targetHolder);
            try {
                return new TransactionContext(source, connection, IsolationLevel.DEFAULT, CreatedBy.JDBC_UTIL, false, false,
                        new JdbcUtil.SpringBinding(source, target, outerHolder));
            } finally {
                TransactionSynchronizationManager.unbindResource(target);
                TransactionSynchronizationManager.unbindResource(middle);
                TransactionSynchronizationManager.unbindResource(source);
            }
        }
    }
}
