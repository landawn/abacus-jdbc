package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.core.InfrastructureProxy;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.parser.ParserUtil;

@Tag("2025")
class TransactionCallbackIsolationTest {

    public static final class CompositeKey {
        public Object[] id;
        public int version;
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void changingTheArrayTypeIsAnApplicationEditEvenWithEqualElements(final boolean nested) {
        final CompositeKey key = new CompositeKey();
        final var snapshot = RollbackActionLog.captureIdValues(List.of(key), List.of("id", "version"), ParserUtil.getBeanInfo(CompositeKey.class));
        key.id = nested ? new Object[] { new String[] { "x" } } : new String[] { "x" };
        key.version = 1;
        snapshot.recordWrittenValues();

        final Object[] edited = nested ? new Object[] { new Object[] { "x" } } : new Object[] { "x" };
        key.id = edited;
        snapshot.run();

        assertSame(edited, key.id);
        assertEquals(1, key.version);
    }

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

            // With synchronization disabled, this is the last opportunity to report a fatal failure.
            assertSame(fatal, assertThrows(InternalError.class,
                    () -> owner.forEachParticipantLog(false, log -> log.completeNestedRollback(nested, JdbcUtil.SpringRollbackActions::logSavepointFailure))));
            assertEquals(2, calls.get());
            // The other participant's ordinary Error is kept too, suppressed on the VM error.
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
            // A pending nested begin on another manager initially protects these earlier actions.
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
            java.lang.ref.Reference.reachabilityFence(scope);
        }
    }

    @Test
    void completedNestedSavepointCannotConsumeWorkRegisteredByItsOwnRollbackCallback() {
        final var log = new RollbackActionLog();
        final Object nested = new Object();
        final List<String> calls = new ArrayList<>();
        log.mark(nested);
        log.add(() -> {
            calls.add("nested");
            log.add(() -> calls.add("later"));
            log.completeNestedRollback(nested, failure -> fail(failure));
        });

        log.completeNestedRollback(nested, failure -> fail(failure));
        assertEquals(List.of("nested"), calls);
        log.runNewestFirst(failure -> fail(failure));
        assertEquals(List.of("nested", "later"), calls);
    }

    @Test
    void trackedNestedRollbackCanStillFindItsBoundaryAfterSpringReleasesTheJdbcSavepoint() throws ReflectiveOperationException {
        final var log = new RollbackActionLog();
        final Object nested = new Object();
        final AtomicInteger calls = new AtomicInteger();
        log.add(() -> fail("The enclosing scope is still active"));
        final var mark = log.mark(new Object());
        mark.bindToScope(new WeakReference<>(nested));

        // Spring can release its JDBC object before afterRollback reports the nested status.
        final var field = mark.getClass().getDeclaredField("savepointRef");
        field.setAccessible(true);
        ((WeakReference<?>) field.get(mark)).clear();
        for (int i = 0; i < RollbackActionLog.MIN_PURGE_THRESHOLD; i++) {
            log.add(calls::incrementAndGet);
        }

        log.completeNestedRollback(nested, failure -> fail(failure));
        assertEquals(RollbackActionLog.MIN_PURGE_THRESHOLD, calls.get());
        assertEquals(1, log.size());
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
                        // The new transaction is not registered yet. This independent write must survive its rollback.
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
                FailingLogAppender.withLoggerThrowingErrorOn(phase.startsWith("Created") ? JdbcUtil.class : SqlTransaction.class, phase, new AtomicInteger(),
                        () -> failure,
                        () -> assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.beginTransaction(target, IsolationLevel.SERIALIZABLE))));
                assertTrue(JdbcUtil.isSpringTransactionalUsed(target));
                assertNull(SqlTransaction.CreatedBy.JDBC_UTIL.current(target));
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
                    // The second transaction deliberately chooses the opposite outcome.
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
                    assertSame(outer.context(), SqlTransaction.CreatedBy.JDBC_UTIL.current(db));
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

    private static final class SpringAlias extends DelegatingDataSource implements InfrastructureProxy {
        SpringAlias(final DataSource target) {
            super(target);
        }

        @Override
        public Object getWrappedObject() {
            return getTargetDataSource();
        }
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

        // An already bound proxy may have a holder of its own without a binding for its target.
        TransactionSynchronizationManager.bindResource(source, holder);
        try {
            final var failure = assertThrows(UncheckedSQLException.class, () -> JdbcUtil.beginTransaction(source));
            assertSame(setup, failure.getCause());
            assertEquals(List.of(cleanup), List.of(failure.getSuppressed()));
            assertFalse(holder.isOpen());
            assertTrue(JdbcUtil.isSpringTransactionalUsed(source));
            assertNull(SqlTransaction.CreatedBy.JDBC_UTIL.current(source));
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
                    // Releasing a request made before the local transaction must leave Spring's connection open.
                    JdbcUtil.releaseConnection(earlier, second);
                    JdbcUtil.executeUpdate(first, "INSERT INTO items VALUES (1)");
                    try (var nested = JdbcUtil.beginTransaction(first)) {
                        assertSame(outer.connection(), nested.connection());
                        nested.commit();
                    }
                    // These use a distinct registration. A commit here must never commit row 1.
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
            // A transaction Spring actually owns still covers both wrappers.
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
                // Leave the new Spring holder bound until failed setup has released the old one's request.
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

    private static List<Integer> readIds(final Connection connection) {
        try {
            return JdbcUtil.prepareQuery(connection, "SELECT id FROM items ORDER BY id").list(Integer.class);
        } catch (final SQLException e) {
            throw new AssertionError(e);
        }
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
            Mockito.doAnswer(invocation -> {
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
        assertNull(SqlTransaction.CreatedBy.JDBC_UTIL.current(source));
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
            Mockito.doAnswer(invocation -> {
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
        assertNull(SqlTransaction.CreatedBy.JDBC_UTIL.current(source));
        verify(connection).rollback();
        verify(connection).close();
    }
}
