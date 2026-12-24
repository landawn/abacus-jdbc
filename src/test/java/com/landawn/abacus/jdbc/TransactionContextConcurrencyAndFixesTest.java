package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;

class TransactionContextConcurrencyAndFixesTest extends TestBase {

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

    // -------------------------------------------------------------------------
    // F097: _completing keeps volatile _status truthful during healthy commit/rollback
    // -------------------------------------------------------------------------

    /** The in-flight flag is cleared whatever the outcome: a query run afterwards learns the final status. */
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

    // -------------------------------------------------------------------------
    // F098: callOutsideTransaction keeps suspended participants visible under SYNCHRONIZATION_NEVER
    // -------------------------------------------------------------------------

    @Test
    void callOutsideTransactionDeliversUnsynchronizedNestedCommitAndRollbackToSuspendedParticipant() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:suspended_nested_" + UUID.randomUUID());
        try (Connection keeper = ds.getConnection()) {
            JdbcUtil.executeUpdate(keeper, "CREATE TABLE tx_ctx_fix_row (id BIGINT PRIMARY KEY)");
            final RowDao dao = JdbcUtil.createDao(RowDao.class, ds);
            final DataSourceTransactionManager tm = new DataSourceTransactionManager(ds);
            tm.setTransactionSynchronization(DataSourceTransactionManager.SYNCHRONIZATION_NEVER);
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

    // -------------------------------------------------------------------------
    // F099: rollback actions run with _changingScopes == false after isolation-restore failure
    // -------------------------------------------------------------------------

    @Test
    void rollbackActionsCanChangeScopesAfterIsolationRestoreFailureOnEntryAndLeakedNestedCommit() throws SQLException {
        // Case (a): nested beginTransaction(SERIALIZABLE) where both set and restore fail.
        final DataSource dsEntry = mock(DataSource.class);
        final Connection connEntry = mock(Connection.class);
        final AtomicBoolean failIsoEntry = new AtomicBoolean(false);
        when(dsEntry.getConnection()).thenReturn(connEntry);
        when(connEntry.getAutoCommit()).thenReturn(true);
        when(connEntry.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        org.mockito.Mockito.doAnswer(inv -> {
            if (failIsoEntry.get()) {
                throw new SQLException("isolation failed");
            }
            return null;
        }).when(connEntry).setTransactionIsolation(org.mockito.ArgumentMatchers.anyInt());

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
            assertEquals(null, callbackFailureEntry.get());
            assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
        }

        // Case (b): nested middle.commit() with a leaked inner scope where restoring outer's isolation fails.
        final DataSource dsExit = mock(DataSource.class);
        final Connection connExit = mock(Connection.class);
        final AtomicBoolean failIsoExit = new AtomicBoolean(false);
        when(dsExit.getConnection()).thenReturn(connExit);
        when(connExit.getAutoCommit()).thenReturn(true);
        when(connExit.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        org.mockito.Mockito.doAnswer(inv -> {
            if (failIsoExit.get()) {
                throw new SQLException("restore failed");
            }
            return null;
        }).when(connExit).setTransactionIsolation(org.mockito.ArgumentMatchers.anyInt());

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
                assertEquals(null, callbackFailureExit.get());
                assertEquals(SqlTransaction.Status.MARKED_ROLLBACK, outer.status());
            } finally {
                failIsoExit.set(false);
                middle.rollbackIfNotCommitted();
            }
        }
    }

    // -------------------------------------------------------------------------
    // F100: commitOpenScope rolls back and releases connection if exitScope throws after popping outermost scope
    // -------------------------------------------------------------------------

    @Test
    @SuppressWarnings("unchecked")
    void commitOpenScopeRollsBackAndReleasesConnectionWhenExitThrowsAfterOutermostPop() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

        final Field registrationsField = SqlTransaction.CreatedBy.class.getDeclaredField("registrations");
        registrationsField.setAccessible(true);
        final ThreadLocal<IdentityHashMap<DataSource, TransactionContext>> registrations = (ThreadLocal<IdentityHashMap<DataSource, TransactionContext>>) registrationsField
                .get(SqlTransaction.CreatedBy.JDBC_UTIL);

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

    // -------------------------------------------------------------------------
    // F101: re-entrant nested.commit() during exit logging reports scope-change error
    // -------------------------------------------------------------------------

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

    // -------------------------------------------------------------------------
    // F103: post-commit warning differentiates successful rollback with action/cleanup error
    // -------------------------------------------------------------------------

    @Test
    void postCommitWarningSaysRollbackSucceededWhenRollbackActionFails() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        org.mockito.Mockito.doThrow(new SQLException("commit boom")).when(conn).commit();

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
}
